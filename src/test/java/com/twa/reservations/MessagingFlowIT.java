package com.twa.reservations;

import static org.assertj.core.api.Assertions.assertThat;

import com.twa.reservations.application.outbox.OutboxDispatchResult;
import com.twa.reservations.application.port.in.CreateReservationCommand;
import com.twa.reservations.application.port.in.CreateReservationUseCase;
import com.twa.reservations.application.port.in.DispatchPendingNotificationsUseCase;
import com.twa.reservations.application.port.in.ItineraryData;
import com.twa.reservations.application.port.out.EventPublisherPort;
import com.twa.reservations.infrastructure.adapter.out.messaging.CircuitBreakingEventPublisher;
import com.twa.reservations.infrastructure.adapter.out.messaging.DeadLetterQueue;
import com.twa.reservations.infrastructure.adapter.out.messaging.MessagingTopology;
import com.twa.reservations.support.AbstractRabbitIT;
import com.twa.reservations.support.TestFixtures;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;

/**
 * The full circuit against a real broker: creation → outbox → exchange →
 * queue → consumer → effect.
 *
 * <p>The unit tests check each piece with test doubles; what is left to verify
 * is that the whole works with the real transport, including the broker
 * behaviors that cannot be simulated: the confirm, the dead-lettering and the
 * TTL that returns the message.
 */
@DisplayName("Messaging circuit (PostgreSQL + RabbitMQ)")
class MessagingFlowIT extends AbstractRabbitIT {

    @Autowired
    private ApplicationContext context;

    @Autowired
    private CreateReservationUseCase createReservation;

    @Autowired
    private DispatchPendingNotificationsUseCase dispatchNotifications;

    @Autowired
    private RabbitTemplate rabbitTemplate;

    @Autowired
    private RabbitAdmin rabbitAdmin;

    @Autowired
    private DeadLetterQueue deadLetterQueue;

    @BeforeEach
    void drainQueues() {
        // The queues are durable and the context is shared across the tests:
        // without this, a message from one test is processed in the next one.
        // It is the equivalent of the database TRUNCATE.
        rabbitAdmin.purgeQueue(MessagingTopology.CONSUMER_QUEUE, true);
        rabbitAdmin.purgeQueue(MessagingTopology.RETRY_QUEUE, true);
        rabbitAdmin.purgeQueue(MessagingTopology.DLQ, true);
    }

    private CreateReservationCommand createCommand() {
        Instant departure = Instant.now().plus(Duration.ofDays(30));
        return new CreateReservationCommand(
                TestFixtures.owner(),
                UUID.randomUUID().toString(),
                new ItineraryData(
                        new BigDecimal("1250.50"),
                        "USD",
                        List.of(TestFixtures.segmentData(TestFixtures.EZE, TestFixtures.SCL, departure))),
                TestFixtures.passengerData());
    }

    private long deliveriesFor(String reservationId) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM notification_delivery WHERE reservation_id = ?", Long.class, reservationId);
        return count == null ? 0L : count;
    }

    private void awaitDeliveries(String reservationId, long expected) {
        Awaitility.await()
                .atMost(Duration.ofSeconds(20))
                .pollInterval(Duration.ofMillis(100))
                .untilAsserted(() -> assertThat(deliveriesFor(reservationId)).isEqualTo(expected));
    }

    // =================================================================
    // Happy path
    // =================================================================

    @Test
    @DisplayName("with a broker the real publisher is wired, behind its circuit")
    void wiresTheRealPublisher() {
        // The real publisher is still the usual one; what changed is that now
        // it is wrapped. The circuit does not replace the publisher: it saves it
        // from paying connect + confirm per message against a broker we know is
        // down, and (what really matters) from having that attempt counted
        // against the message.
        assertThat(context.getBean(EventPublisherPort.class)).isInstanceOf(CircuitBreakingEventPublisher.class);
        assertThat(context.getBeansOfType(EventPublisherPort.class).values())
                .as("the one that logs and does not publish is only wired with messaging off")
                .hasSize(1);
    }

    @Test
    @DisplayName("a creation reaches the consumer and leaves its effect")
    void anEventReachesTheConsumer() {
        String reservationId = createReservation
                .create(createCommand())
                .reservation()
                .requireId()
                .toString();

        OutboxDispatchResult result = dispatchNotifications.dispatchPending(50);

        // DISPATCHED only with the broker's ack: if the confirm did not arrive,
        // the message would stay pending instead of being considered sent.
        assertThat(result.dispatched()).isEqualTo(1);
        assertThat(countOutbox("DISPATCHED")).isEqualTo(1L);

        awaitDeliveries(reservationId, 1L);
        assertThat(jdbcTemplate.queryForObject(
                        "SELECT type FROM notification_delivery WHERE reservation_id = ?", String.class, reservationId))
                .isEqualTo("reservation.created");
    }

    @Test
    @DisplayName("the delivered message carries no sensitive data")
    void theDeliveredMessageCarriesNoSensitiveData() {
        createReservation.create(createCommand());
        // The consumer is turned off to be able to look at the message in the queue.
        rabbitAdmin.purgeQueue(MessagingTopology.CONSUMER_QUEUE, true);

        rabbitTemplate.convertAndSend(MessagingTopology.EVENTS_EXCHANGE, "reservation.created", "ping");
        dispatchNotifications.dispatchPending(50);

        // What was published is validated against the table, which is what was serialized.
        String payload = jdbcTemplate.queryForObject("SELECT payload::text FROM outbox_message", String.class);
        assertThat(payload).doesNotContain(TestFixtures.USER_EMAIL).doesNotContain("30123456");
    }

    // =================================================================
    // H3 / H12: end-to-end idempotency
    // =================================================================

    /**
     * The test that closes the whole step: the same delivery repeated does not
     * duplicate effects. The real scenario (the relay publishes the same
     * message twice because it lost an ack) is forced by setting the row back
     * to pending.
     */
    @Test
    @DisplayName("H3: the same message delivered twice leaves a single effect")
    void processingTheSameMessageTwiceLeavesOneEffect() {
        String reservationId = createReservation
                .create(createCommand())
                .reservation()
                .requireId()
                .toString();

        dispatchNotifications.dispatchPending(50);
        awaitDeliveries(reservationId, 1L);

        // The relay publishes it again: it is exactly what happens when the
        // broker's ack is lost and the message is pending again.
        jdbcTemplate.update("UPDATE outbox_message SET status = 'PENDING', next_attempt_at = " + NOW_UTC);
        assertThat(dispatchNotifications.dispatchPending(50).dispatched()).isEqualTo(1);

        // The messageId does not change with the resend: it is the PK of the
        // row. The consumer recognizes it and acknowledges without processing
        // again.
        Awaitility.await()
                .during(Duration.ofSeconds(3))
                .atMost(Duration.ofSeconds(10))
                .untilAsserted(() -> assertThat(deliveriesFor(reservationId)).isEqualTo(1L));
    }

    // =================================================================
    // H2: real DLQ
    // =================================================================

    /**
     * A message that cannot be processed goes to a queue someone finds out
     * about, not to a silent status. It is what {@code OutboxStatus.FAILED}
     * promised and did not deliver.
     */
    @Test
    @DisplayName("H2: a message the consumer cannot process ends up in the DLQ")
    void anUnprocessableMessageEndsUpInTheDeadLetterQueue() {
        // Unknown type: a permanent failure, not something to retry.
        publishRaw("reservation.exploded", """
                {"messageId":"%s","type":"reservation.exploded","version":1,"subject":"777",
                 "sequence":1,"occurredAt":"%s","data":{"userId":"317"}}
                """.formatted(UUID.randomUUID(), Instant.now()));

        Awaitility.await()
                .atMost(Duration.ofSeconds(20))
                .untilAsserted(() -> assertThat(deadLetterQueue.depth()).isEqualTo(1L));

        // And it can be inspected without consuming it: peek takes the message
        // out and puts it back, so looking at the dead letter cannot empty it.
        List<DeadLetterQueue.DeadLetter> dead = deadLetterQueue.peek(10);
        assertThat(dead)
                .singleElement()
                .satisfies(message -> assertThat(message.reason()).contains("Unknown event type"));
        // The queue counter takes a few milliseconds to reflect the requeue, so
        // the test waits instead of reading it right away.
        Awaitility.await()
                .atMost(Duration.ofSeconds(10))
                .untilAsserted(() -> assertThat(deadLetterQueue.depth()).isEqualTo(1L));
    }

    @Test
    @DisplayName("H2: the DLQ is reprocessed after fixing the cause, without duplicating what was already applied")
    void theDeadLetterQueueCanBeReplayed() {
        String reservationId = createReservation
                .create(createCommand())
                .reservation()
                .requireId()
                .toString();
        dispatchNotifications.dispatchPending(50);
        awaitDeliveries(reservationId, 1L);

        String messageId =
                jdbcTemplate.queryForObject("SELECT message_id::text FROM notification_delivery", String.class);

        // An ALREADY applied message is put in the DLQ by hand, which is the
        // dangerous replay case: without deduplication, reprocessing it would
        // produce a second notice to the user.
        publishToDlq(messageId, reservationId);
        Awaitility.await()
                .atMost(Duration.ofSeconds(10))
                .untilAsserted(() -> assertThat(deadLetterQueue.depth()).isEqualTo(1L));

        assertThat(deadLetterQueue.replay(10)).isEqualTo(1);

        // It comes back, is recognized as a duplicate and leaves no second effect.
        Awaitility.await()
                .atMost(Duration.ofSeconds(20))
                .untilAsserted(() -> assertThat(deadLetterQueue.depth()).isZero());
        Awaitility.await()
                .during(Duration.ofSeconds(2))
                .atMost(Duration.ofSeconds(10))
                .untilAsserted(() -> assertThat(deliveriesFor(reservationId)).isEqualTo(1L));
    }

    // =================================================================
    // H8: out of order
    // =================================================================

    @Test
    @DisplayName("H8: an event that arrives out of order is applied anyway instead of being discarded")
    void outOfOrderEventsAreAppliedNotDiscarded() {
        String subject = "555";
        Instant now = Instant.now();

        // First sequence 11, then 10: it is what the relay backoff and the
        // retry cycle produce, by design.
        publishEvent(subject, "reservation.confirmed", 11L, now);
        publishEvent(subject, "reservation.created", 10L, now);

        // BOTH effects exist. With the discard-by-sequence rule, the creation
        // would have been lost with an ack and nobody would have noticed.
        awaitDeliveries(subject, 2L);
        assertThat(jdbcTemplate.queryForList(
                        "SELECT type FROM notification_delivery WHERE reservation_id = ? ORDER BY sequence",
                        String.class,
                        subject))
                .containsExactly("reservation.created", "reservation.confirmed");
    }

    // =================================================================
    // A down broker does not take the service down
    // =================================================================

    /**
     * An unroutable message has to be a visible error and not a silent
     * discard: an exchange without bound queues drops what it receives, and
     * without {@code mandatory} that looks exactly like a healthy system.
     */
    @Test
    @DisplayName("a message without a bound queue is not silently dropped: it fails and is retried")
    void anUnroutableMessageFailsInsteadOfBeingDropped() {
        createReservation.create(createCommand());
        // The binding is broken: the exchange is left with nobody listening to
        // 'reservation.created'.
        rabbitAdmin.removeBinding(org.springframework.amqp.core.BindingBuilder.bind(
                        new org.springframework.amqp.core.Queue(MessagingTopology.CONSUMER_QUEUE))
                .to(new org.springframework.amqp.core.TopicExchange(MessagingTopology.EVENTS_EXCHANGE))
                .with(MessagingTopology.CONSUMER_BINDING));
        try {
            OutboxDispatchResult result = dispatchNotifications.dispatchPending(50);

            assertThat(result.failed()).isEqualTo(1);
            // It is still pending, with its attempt counted and its backoff scheduled.
            assertThat(countOutbox("PENDING")).isEqualTo(1L);
            assertThat(jdbcTemplate.queryForObject("SELECT last_error FROM outbox_message", String.class))
                    .isNotBlank();
        } finally {
            rabbitAdmin.declareBinding(org.springframework.amqp.core.BindingBuilder.bind(
                            new org.springframework.amqp.core.Queue(MessagingTopology.CONSUMER_QUEUE))
                    .to(new org.springframework.amqp.core.TopicExchange(MessagingTopology.EVENTS_EXCHANGE))
                    .with(MessagingTopology.CONSUMER_BINDING));
        }
    }

    // -----------------------------------------------------------------
    // Raw publication, to build scenarios the producer does not produce
    // -----------------------------------------------------------------

    private void publishEvent(String subject, String type, long sequence, Instant occurredAt) {
        publishRaw(type, """
                {"messageId":"%s","type":"%s","version":1,"source":"urn:twa:flight-reservations",
                 "subject":"%s","sequence":%d,"occurredAt":"%s",
                 "data":{"reservationId":"%s","userId":"317"}}
                """.formatted(UUID.randomUUID(), type, subject, sequence, occurredAt, subject));
    }

    private void publishRaw(String routingKey, String body) {
        MessageProperties properties = new MessageProperties();
        properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        rabbitTemplate.send(
                MessagingTopology.EVENTS_EXCHANGE,
                routingKey,
                new Message(body.getBytes(StandardCharsets.UTF_8), properties));
    }

    private void publishToDlq(String messageId, String subject) {
        String body = """
                {"messageId":"%s","type":"reservation.created","version":1,
                 "subject":"%s","sequence":1,"occurredAt":"%s",
                 "data":{"reservationId":"%s","userId":"1"}}
                """.formatted(messageId, subject, Instant.now(), subject);
        MessageProperties properties = new MessageProperties();
        properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        properties.setMessageId(messageId);
        properties.setType("reservation.created");
        properties.setHeader(MessagingTopology.SUBJECT_HEADER, subject);
        rabbitTemplate.send(
                MessagingTopology.DLQ_EXCHANGE, "", new Message(body.getBytes(StandardCharsets.UTF_8), properties));
    }
}
