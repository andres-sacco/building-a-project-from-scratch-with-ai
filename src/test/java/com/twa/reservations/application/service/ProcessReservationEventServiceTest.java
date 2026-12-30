package com.twa.reservations.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.twa.reservations.application.exception.UnprocessableEventException;
import com.twa.reservations.application.notification.NotificationDelivery;
import com.twa.reservations.application.port.in.EventProcessingOutcome;
import com.twa.reservations.application.port.in.InboundEvent;
import com.twa.reservations.application.port.out.NotificationDeliveryPort;
import com.twa.reservations.application.port.out.ProcessedMessagePort;
import com.twa.reservations.support.MutableClock;
import com.twa.reservations.support.TestFixtures;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The consuming side that this repository controls.
 *
 * <p>With in-memory doubles and not with mocks: what has to be proven is that
 * processing twice leaves <b>the same state</b>, and that is asserted by
 * counting accumulated effects, not by verifying invocations. A mock that
 * confirms "it was called once" says nothing about the resulting state.
 */
@DisplayName("ProcessReservationEventService (consumer)")
class ProcessReservationEventServiceTest {

    private static final String SUBJECT = "8421";
    private static final String USER = "317";

    private FakeProcessedMessages processedMessages;
    private FakeDeliveries deliveries;
    private MutableClock clock;
    private ProcessReservationEventService service;

    @BeforeEach
    void setUp() {
        processedMessages = new FakeProcessedMessages();
        deliveries = new FakeDeliveries();
        clock = MutableClock.at(TestFixtures.NOW);
        service = new ProcessReservationEventService(processedMessages, deliveries, clock);
    }

    private InboundEvent event(String messageId, String type, long sequence) {
        return event(messageId, type, sequence, clock.instant());
    }

    private static InboundEvent event(String messageId, String type, long sequence, Instant occurredAt) {
        return new InboundEvent(
                messageId, type, 1, "urn:twa:flight-reservations", SUBJECT, sequence, USER, occurredAt, "corr-1");
    }

    // -----------------------------------------------------------------
    // H3 / H12: idempotency
    // -----------------------------------------------------------------

    /**
     * The central test of the whole step: delivery is at-least-once, so the
     * same message arrives more than once by design. Processing it twice has
     * to leave exactly the same state.
     */
    @Test
    @DisplayName("H3: the same message processed twice leaves a single effect")
    void processingTheSameMessageTwiceLeavesOneEffect() {
        InboundEvent first = event("m-1", "reservation.confirmed", 11L);

        assertThat(service.process(first)).isEqualTo(EventProcessingOutcome.APPLIED);
        assertThat(service.process(first)).isEqualTo(EventProcessingOutcome.DUPLICATE);

        assertThat(deliveries.countFor(SUBJECT)).isEqualTo(1);
        assertThat(deliveries.all()).extracting(NotificationDelivery::messageId).containsExactly("m-1");
    }

    @Test
    @DisplayName("H3: five deliveries of the same message still leave a single effect")
    void isIdempotentAcrossManyRedeliveries() {
        InboundEvent redelivered = event("m-1", "reservation.created", 10L);

        for (int i = 0; i < 5; i++) {
            service.process(redelivered);
        }

        assertThat(deliveries.countFor(SUBJECT)).isEqualTo(1);
    }

    @Test
    @DisplayName("two different messages of the same reservation leave two effects")
    void differentMessagesAreNotDuplicates() {
        service.process(event("m-1", "reservation.created", 10L));
        service.process(event("m-2", "reservation.confirmed", 11L));

        assertThat(deliveries.countFor(SUBJECT)).isEqualTo(2);
    }

    /**
     * H12: the dedupe runs <b>before</b> any retry decision.
     *
     * <p>It is the only thing that contains the multiplication of a message
     * that is requeued several times, and it only contains it if it runs first:
     * if the consumer decided to retry before deduplicating, each round would
     * leave one more effect.
     */
    @Test
    @DisplayName("H12: the dedupe runs before validation, so a duplicate cannot go to the DLQ")
    void deduplicationRunsBeforeValidation() {
        InboundEvent applied = event("m-1", "reservation.created", 10L);
        service.process(applied);

        // The same message comes back, but with a type this consumer no longer
        // recognizes (a rule that was tightened after applying it). It is
        // acknowledged as a duplicate instead of being sent to the DLQ: its
        // effect is already done and reprocessing it cannot change anything.
        InboundEvent sameIdUnknownType = new InboundEvent(
                "m-1",
                "reservation.exploded",
                1,
                "urn:twa:flight-reservations",
                SUBJECT,
                10L,
                USER,
                clock.instant(),
                null);

        assertThat(service.process(sameIdUnknownType)).isEqualTo(EventProcessingOutcome.DUPLICATE);
        assertThat(deliveries.countFor(SUBJECT)).isEqualTo(1);
    }

    // -----------------------------------------------------------------
    // H8: disorder
    // -----------------------------------------------------------------

    /**
     * H8: the discard rule by {@code sequence} erased legitimate events.
     *
     * <p>The exact scenario of the finding: {@code created} (seq 10) goes into
     * the 30 s retry, {@code confirmed} (seq 11) is processed, and 10 comes
     * back. With the old rule the consumer discarded it and did an {@code ack}:
     * the user never received the creation and <b>nobody found out</b>, because
     * for the broker the message had been processed fine.
     */
    @Test
    @DisplayName("H8: a different event that arrives out of order is applied anyway and recorded as an anomaly")
    void appliesOutOfOrderEventsInsteadOfDiscardingThem() {
        service.process(event("m-confirmed", "reservation.confirmed", 11L));

        EventProcessingOutcome outcome = service.process(event("m-created", "reservation.created", 10L));

        assertThat(outcome).isEqualTo(EventProcessingOutcome.APPLIED_OUT_OF_ORDER);
        // Both effects exist: the creation was NOT lost.
        assertThat(deliveries.countFor(SUBJECT)).isEqualTo(2);
        assertThat(deliveries.all())
                .extracting(NotificationDelivery::messageId)
                .containsExactly("m-confirmed", "m-created");
    }

    @Test
    @DisplayName("H8: disorder and duplicates are different things and are resolved differently")
    void tellsApartOutOfOrderFromDuplicate() {
        InboundEvent created = event("m-created", "reservation.created", 10L);
        service.process(event("m-confirmed", "reservation.confirmed", 11L));

        // Different messageId, lower sequence: it is NOT a duplicate.
        assertThat(service.process(created)).isEqualTo(EventProcessingOutcome.APPLIED_OUT_OF_ORDER);
        // Same messageId: it is one.
        assertThat(service.process(created)).isEqualTo(EventProcessingOutcome.DUPLICATE);

        assertThat(deliveries.countFor(SUBJECT)).isEqualTo(2);
    }

    @Test
    @DisplayName("an in-order event is not marked as an anomaly")
    void inOrderEventsAreNotAnomalies() {
        service.process(event("m-created", "reservation.created", 10L));

        assertThat(service.process(event("m-confirmed", "reservation.confirmed", 11L)))
                .isEqualTo(EventProcessingOutcome.APPLIED);
    }

    // -----------------------------------------------------------------
    // Permanent failures
    // -----------------------------------------------------------------

    @Test
    @DisplayName("an unknown type cannot be processed: it goes to the DLQ, not to retries")
    void rejectsUnknownTypes() {
        InboundEvent unknown = event("m-1", "reservation.exploded", 10L);

        assertThatThrownBy(() -> service.process(unknown))
                .isInstanceOf(UnprocessableEventException.class)
                .hasMessageContaining("reservation.exploded");

        assertThat(deliveries.countFor(SUBJECT)).isZero();
    }

    @Test
    @DisplayName("a schema version that is not understood cannot be processed")
    void rejectsUnsupportedSchemaVersions() {
        InboundEvent v2 = new InboundEvent(
                "m-1",
                "reservation.created",
                2,
                "urn:twa:flight-reservations",
                SUBJECT,
                10L,
                USER,
                clock.instant(),
                null);

        assertThatThrownBy(() -> service.process(v2))
                .isInstanceOf(UnprocessableEventException.class)
                .hasMessageContaining("Schema version 2");
    }

    @Test
    @DisplayName("a fact older than the freshness window is not notified")
    void rejectsStaleEvents() {
        InboundEvent old =
                event("m-1", "reservation.confirmed", 10L, clock.instant().minus(Duration.ofHours(30)));

        assertThatThrownBy(() -> service.process(old))
                .isInstanceOf(UnprocessableEventException.class)
                .hasMessageContaining("exceeds the");

        assertThat(deliveries.countFor(SUBJECT)).isZero();
    }

    @Test
    @DisplayName("a fact inside the window is notified")
    void acceptsEventsInsideTheFreshnessWindow() {
        InboundEvent recent =
                event("m-1", "reservation.confirmed", 10L, clock.instant().minus(Duration.ofHours(23)));

        assertThat(service.process(recent)).isEqualTo(EventProcessingOutcome.APPLIED);
    }

    @Test
    @DisplayName("requires its collaborators")
    void requiresCollaborators() {
        assertThatThrownBy(() -> new ProcessReservationEventService(null, deliveries, clock))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ProcessReservationEventService(processedMessages, null, clock))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ProcessReservationEventService(processedMessages, deliveries, null))
                .isInstanceOf(NullPointerException.class);
    }

    // -----------------------------------------------------------------
    // Doubles
    // -----------------------------------------------------------------

    /** Reproduces the table's {@code INSERT ... ON CONFLICT DO NOTHING}. */
    private static final class FakeProcessedMessages implements ProcessedMessagePort {

        private final Map<String, Long> sequencesById = new HashMap<>();
        private final Map<String, String> subjectsById = new HashMap<>();

        @Override
        public boolean claim(String messageId, String type, String subject, long sequence) {
            if (sequencesById.containsKey(messageId)) {
                return false;
            }
            sequencesById.put(messageId, sequence);
            subjectsById.put(messageId, subject);
            return true;
        }

        @Override
        public long lastAppliedSequence(String subject, String excludingMessageId) {
            return sequencesById.entrySet().stream()
                    .filter(entry -> !entry.getKey().equals(excludingMessageId))
                    .filter(entry -> subject.equals(subjectsById.get(entry.getKey())))
                    .mapToLong(Map.Entry::getValue)
                    .max()
                    .orElse(Long.MIN_VALUE);
        }

        @Override
        public int purgeProcessedBefore(Instant limit) {
            return 0;
        }
    }

    /** Observable effect: what is counted to prove idempotency. */
    private static final class FakeDeliveries implements NotificationDeliveryPort {

        private final List<NotificationDelivery> delivered = new ArrayList<>();

        @Override
        public void deliver(NotificationDelivery delivery) {
            // Same as the table's UNIQUE: a second effect for the same message
            // is not a duplicate notice, it is an error.
            if (delivered.stream().anyMatch(d -> d.messageId().equals(delivery.messageId()))) {
                throw new IllegalStateException("Second delivery for message " + delivery.messageId());
            }
            delivered.add(delivery);
        }

        @Override
        public int countFor(String subject) {
            return (int)
                    delivered.stream().filter(d -> d.subject().equals(subject)).count();
        }

        List<NotificationDelivery> all() {
            return List.copyOf(delivered);
        }
    }
}
