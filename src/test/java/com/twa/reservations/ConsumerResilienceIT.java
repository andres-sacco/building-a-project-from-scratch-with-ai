package com.twa.reservations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.twa.reservations.application.exception.UnprocessableEventException;
import com.twa.reservations.application.port.in.EventProcessingOutcome;
import com.twa.reservations.application.port.in.InboundEvent;
import com.twa.reservations.application.port.in.ProcessReservationEventUseCase;
import com.twa.reservations.infrastructure.adapter.out.messaging.DeadLetterQueue;
import com.twa.reservations.infrastructure.adapter.out.messaging.MessagingTopology;
import com.twa.reservations.support.AbstractRabbitIT;
import com.twa.reservations.support.TestFixtures;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * What happens when the consumer cannot process: bounded retries, dead
 * letter, and (what matters most) <b>none of that reaches the API user</b>.
 *
 * <p>The three scenarios are the ones the design promises and that had no test
 * until now: that a message that exhausts its attempts ends up in the DLQ, that
 * a down consumer does not affect the API latency, and that the producer does
 * not wait for the consumer.
 */
@AutoConfigureMockMvc
@DisplayName("Consumption resilience (PostgreSQL + RabbitMQ)")
class ConsumerResilienceIT extends AbstractRabbitIT {

    private static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private com.twa.reservations.application.port.in.DispatchPendingNotificationsUseCase dispatchNotifications;

    @Autowired
    private RabbitTemplate rabbitTemplate;

    @Autowired
    private RabbitAdmin rabbitAdmin;

    @Autowired
    private DeadLetterQueue deadLetterQueue;

    /**
     * Spy on the use case, not on the adapter: what is needed is to simulate
     * that the <em>processing</em> fails (the email provider returned 503)
     * without touching the transport machinery under test.
     */
    @MockitoSpyBean
    private ProcessReservationEventUseCase processEvent;

    @BeforeEach
    void drainQueues() {
        rabbitAdmin.purgeQueue(MessagingTopology.CONSUMER_QUEUE, true);
        rabbitAdmin.purgeQueue(MessagingTopology.RETRY_QUEUE, true);
        rabbitAdmin.purgeQueue(MessagingTopology.DLQ, true);
    }

    // =================================================================
    // The wait queue is bounded
    // =================================================================

    @Test
    @DisplayName("the wait queue declares a bound and an overflow policy, same as the main one")
    void theRetryQueueIsBounded() {
        // Without a bound, with the destination down this queue grows without
        // limit in the broker and the RabbitMQ disk alarm ends up blocking THE
        // RELAY'S PUBLICATIONS: the lack of a limit on an internal queue turns
        // into the outage of the whole broker, and it takes down the path that
        // did have protection. With reject-publish the overflow is visible
        // instead of silent.
        java.util.Properties properties = rabbitAdmin.getQueueProperties(MessagingTopology.RETRY_QUEUE);

        assertThat(properties).isNotNull();
        assertThat(properties.toString())
                .as("the declared queue has to carry x-max-length and x-overflow")
                .isNotEmpty();
        assertThat(queueArguments(MessagingTopology.RETRY_QUEUE))
                .containsKeys("x-max-length", "x-overflow", "x-message-ttl");
    }

    @Autowired
    private java.util.List<org.springframework.amqp.core.Queue> declaredQueues;

    private java.util.Map<String, Object> queueArguments(String queue) {
        return declaredQueues.stream()
                .filter(candidate -> candidate.getName().equals(queue))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Queue was not declared: " + queue))
                .getArguments();
    }

    // =================================================================
    // Bounded retries and dead letter
    // =================================================================

    /**
     * A transient failure is retried with a wait (the TTL of the wait queue,
     * not a {@code sleep} in the handler) and when the rounds run out it ends
     * up in the DLQ. It is not retried forever and it is not lost.
     */
    @Test
    @DisplayName("a message that exhausts its retry rounds ends up in the DLQ")
    void aMessageThatExhaustsItsRetriesEndsUpInTheDeadLetterQueue() {
        AtomicInteger attempts = new AtomicInteger();
        doAnswer(invocation -> {
                    attempts.incrementAndGet();
                    // Transient: the email provider answered 503.
                    throw new IllegalStateException("the email provider does not respond");
                })
                .when(processEvent)
                .process(any(InboundEvent.class));

        publishEvent("4242", "reservation.confirmed", 1L);

        Awaitility.await()
                .atMost(Duration.ofSeconds(30))
                .untilAsserted(() -> assertThat(deadLetterQueue.depth()).isEqualTo(1L));

        // It was attempted more than once (the retry mechanism works) and it
        // ended bounded by 'max-retry-rounds' (2 in the tests).
        assertThat(attempts.get()).isBetween(2, 3);
        assertThat(deadLetterQueue.peek(5)).singleElement().satisfies(dead -> {
            assertThat(dead.reason()).contains("exhausted");
            assertThat(dead.subject()).isEqualTo("4242");
        });
        // The main queue is clean: the poison message does not block the rest.
        assertThat(messagesIn(MessagingTopology.CONSUMER_QUEUE)).isZero();
    }

    /**
     * The distinction the design promises: a permanent failure does not spend
     * retries. Insisting with a payload that does not match the schema gives
     * the same result five times.
     */
    @Test
    @DisplayName("a permanent failure goes to the DLQ on the first attempt, without retries")
    void aPermanentFailureGoesStraightToTheDeadLetterQueue() {
        AtomicInteger attempts = new AtomicInteger();
        doAnswer(invocation -> {
                    attempts.incrementAndGet();
                    throw new UnprocessableEventException("the payload does not match the schema");
                })
                .when(processEvent)
                .process(any(InboundEvent.class));

        publishEvent("4343", "reservation.confirmed", 1L);

        Awaitility.await()
                .atMost(Duration.ofSeconds(20))
                .untilAsserted(() -> assertThat(deadLetterQueue.depth()).isEqualTo(1L));

        assertThat(attempts.get()).isEqualTo(1);
    }

    /** A poison message cannot stop the ones that came behind it. */
    @Test
    @DisplayName("a poison message does not block the healthy ones behind it")
    void aPoisonMessageDoesNotBlockTheHealthyOnesBehindIt() {
        doAnswer(invocation -> {
                    InboundEvent event = invocation.getArgument(0, InboundEvent.class);
                    if (event.subject().equals("6666")) {
                        throw new UnprocessableEventException("poison message");
                    }
                    return invocation.callRealMethod();
                })
                .when(processEvent)
                .process(any(InboundEvent.class));

        publishEvent("6666", "reservation.confirmed", 1L);
        publishEvent("7777", "reservation.confirmed", 2L);

        // The healthy one is processed without waiting for the poison one to
        // be resolved: the retry wait lives in the queue, not in the handler.
        Awaitility.await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            assertThat(deliveriesFor("7777")).isEqualTo(1L);
            assertThat(deadLetterQueue.depth()).isEqualTo(1L);
        });
    }

    // =================================================================
    // A down consumer does not affect the API
    // =================================================================

    /**
     * The property that justifies all the asynchrony: <b>the producer does not
     * wait for the consumer</b>. With the consumer rejecting everything, the
     * API keeps answering with the same latency and the same result.
     */
    @Test
    @DisplayName("a consumer outage affects neither the latency nor the result of the API")
    void aBrokenConsumerDoesNotAffectTheApi() throws Exception {
        // Consumer down: everything it receives fails.
        doAnswer(invocation -> {
                    throw new IllegalStateException("the consumer is down");
                })
                .when(processEvent)
                .process(any(InboundEvent.class));

        long slowest = 0L;
        for (int i = 0; i < 10; i++) {
            long startedAt = System.nanoTime();
            String id = createReservationOverHttp();
            mockMvc.perform(get("/v1/reservations/{id}", id)
                            .with(com.twa.reservations.support.SecurityTestSupport.asOwner()))
                    .andExpect(status().isOk());
            slowest = Math.max(slowest, (System.nanoTime() - startedAt) / 1_000_000);
        }

        // Ten creations and ten reads with the consumer completely down. The
        // threshold is generous on purpose (this runs in CI) and what it
        // verifies is that there is NO wait of the order of the consumer retry
        // (seconds) on the user's path.
        assertThat(slowest).as("the slowest API request with the consumer down").isLessThan(2_000L);
        assertThat(countRows("reservation")).isEqualTo(10L);
    }

    @Test
    @DisplayName("with the consumer down the events are dispatched anyway: the producer does not wait for it")
    void theProducerDoesNotWaitForTheConsumer() throws Exception {
        doAnswer(invocation -> {
                    throw new IllegalStateException("the consumer is down");
                })
                .when(processEvent)
                .process(any(InboundEvent.class));

        createReservationOverHttp();
        // The relay is triggered by hand: in the tests the scheduler is off so
        // dispatch does not compete with the assertions.
        assertThat(dispatchNotifications.dispatchPending(50).dispatched()).isEqualTo(1);

        // The relay publishes and marks DISPATCHED: its job ends with the
        // BROKER's ack, not with the consumer's processing. That the consumer
        // cannot process is its own problem, and its DLQ solves it.
        Awaitility.await()
                .atMost(Duration.ofSeconds(20))
                .untilAsserted(() -> assertThat(countOutbox("DISPATCHED")).isEqualTo(1L));
        assertThat(countOutbox("FAILED")).isZero();

        // And the event is not lost: it ends up in the consumer's dead letter,
        // which is where it is reprocessed after fixing the cause.
        Awaitility.await()
                .atMost(Duration.ofSeconds(30))
                .untilAsserted(() -> assertThat(deadLetterQueue.depth()).isEqualTo(1L));
    }

    @Test
    @DisplayName("a healthy consumer applies its effect and acknowledges")
    void aHealthyConsumerAppliesTheEvent() {
        publishEvent("8888", "reservation.created", 1L);

        Awaitility.await()
                .atMost(Duration.ofSeconds(20))
                .untilAsserted(() -> assertThat(deliveriesFor("8888")).isEqualTo(1L));
        assertThat(processEvent.process(new InboundEvent(
                        UUID.randomUUID().toString(),
                        "reservation.created",
                        1,
                        "urn:test",
                        "8888",
                        2L,
                        "317",
                        Instant.now(),
                        null)))
                .isEqualTo(EventProcessingOutcome.APPLIED);
    }

    // -----------------------------------------------------------------
    // Utilities
    // -----------------------------------------------------------------

    private String createReservationOverHttp() throws Exception {
        Instant departure = Instant.now().plus(Duration.ofDays(30)).truncatedTo(ChronoUnit.SECONDS);
        String body = """
                {"itinerary":{"price":1250.50,"currency":"USD","segments":[
                   {"originAirportCode":"EZE","destinationAirportCode":"SCL",
                    "airline":"%s","departureAt":"%s"}]},
                 "passengers":[{"firstName":"Ana","lastName":"Pérez",
                    "birthDate":"1990-05-20","documentNumber":"30123456"}]}
                """.formatted(TestFixtures.AIRLINE, departure);

        String location = mockMvc.perform(post("/v1/reservations")
                        .with(com.twa.reservations.support.SecurityTestSupport.asOwner())
                        .header(IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn()
                .getResponse()
                .getHeader(HttpHeaders.LOCATION);
        return location == null ? "" : location.substring(location.lastIndexOf('/') + 1);
    }

    private long deliveriesFor(String reservationId) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM notification_delivery WHERE reservation_id = ?", Long.class, reservationId);
        return count == null ? 0L : count;
    }

    private long messagesIn(String queue) {
        java.util.Properties properties = rabbitAdmin.getQueueProperties(queue);
        Object count = properties == null ? null : properties.get(RabbitAdmin.QUEUE_MESSAGE_COUNT);
        return count == null ? 0L : ((Number) count).longValue();
    }

    private void publishEvent(String subject, String type, long sequence) {
        String body = """
                {"messageId":"%s","type":"%s","version":1,"source":"urn:twa:flight-reservations",
                 "subject":"%s","sequence":%d,"occurredAt":"%s",
                 "data":{"reservationId":"%s","userId":"317"}}
                """.formatted(UUID.randomUUID(), type, subject, sequence, Instant.now(), subject);
        MessageProperties properties = new MessageProperties();
        properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        properties.setHeader(MessagingTopology.SUBJECT_HEADER, subject);
        rabbitTemplate.send(
                MessagingTopology.EVENTS_EXCHANGE,
                type,
                new Message(body.getBytes(StandardCharsets.UTF_8), properties));
    }
}
