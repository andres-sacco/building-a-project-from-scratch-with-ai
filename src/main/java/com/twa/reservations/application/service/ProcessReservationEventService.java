package com.twa.reservations.application.service;

import com.twa.reservations.application.exception.UnprocessableEventException;
import com.twa.reservations.application.notification.NotificationDelivery;
import com.twa.reservations.application.port.in.EventProcessingOutcome;
import com.twa.reservations.application.port.in.InboundEvent;
import com.twa.reservations.application.port.in.ProcessReservationEventUseCase;
import com.twa.reservations.application.port.out.NotificationDeliveryPort;
import com.twa.reservations.application.port.out.ProcessedMessagePort;
import com.twa.reservations.domain.event.ReservationCancelled;
import com.twa.reservations.domain.event.ReservationConfirmed;
import com.twa.reservations.domain.event.ReservationCreated;
import com.twa.reservations.domain.event.ReservationModified;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Applies a reservation fact received through messaging.
 *
 * <p>All the consuming logic lives here and not in the broker adapter, which
 * is what lets us test idempotency, disorder and failure classification with
 * unit tests and without a running broker.
 *
 * <h2>Idempotency: claiming the id comes first and the database does it</h2>
 * The {@code claim} is an {@code INSERT} whose PK is the {@code messageId}.
 * The database makes the decision, not a prior query from the application,
 * which would have a race between the {@code SELECT} and the {@code INSERT}
 * with two concurrent consumers. And it happens <b>before</b> anything else,
 * including the decision to retry: it is the only thing that contains the
 * multiplication of a message that is requeued several times.
 *
 * <p>The deduplication record and the effect are written in the same
 * transaction. If the effect fails, the id is not left marked as seen and the
 * message can be retried; if it were marked separately, a failure of the
 * effect would leave the message "processed" without having been processed.
 *
 * <h2>Disorder: it is detected and applied, never discarded</h2>
 * See {@link EventProcessingOutcome#APPLIED_OUT_OF_ORDER}.
 */
@Service
public class ProcessReservationEventService implements ProcessReservationEventUseCase {

    private static final Logger log = LoggerFactory.getLogger(ProcessReservationEventService.class);

    /** The four facts of the contract. A type outside this list cannot be processed. */
    private static final Set<String> KNOWN_TYPES = Set.of(
            ReservationCreated.TYPE, ReservationConfirmed.TYPE,
            ReservationModified.TYPE, ReservationCancelled.TYPE);

    /** Major schema version this consumer understands. */
    private static final int SUPPORTED_SCHEMA_VERSION = 1;

    /**
     * Beyond this the notification stops making sense: a "your reservation was
     * confirmed" that arrives three days late is worse than a ticket.
     *
     * <p>The window lives here and not as the queue's {@code x-message-ttl} on
     * purpose. With a retry cycle, a queue TTL either restarts the clock on
     * every round (and bounds nothing) or dead-letters the message to the same
     * waiting queue it came from, which is a loop. Here it is an explicit,
     * visible rule with a test.
     */
    private static final Duration FRESHNESS_WINDOW = Duration.ofHours(24);

    private final ProcessedMessagePort processedMessages;
    private final NotificationDeliveryPort notificationDeliveries;
    private final Clock clock;

    public ProcessReservationEventService(
            ProcessedMessagePort processedMessages, NotificationDeliveryPort notificationDeliveries, Clock clock) {
        this.processedMessages = Objects.requireNonNull(processedMessages);
        this.notificationDeliveries = Objects.requireNonNull(notificationDeliveries);
        this.clock = Objects.requireNonNull(clock);
    }

    @Override
    @Transactional(timeout = 2)
    public EventProcessingOutcome process(InboundEvent event) {
        Objects.requireNonNull(event, "The event is required");

        // 1. Deduplicate. First of all, and before validation: a duplicate of
        //    a message already applied is acknowledged without looking at it
        //    again, and without risking that a stricter validation than
        //    yesterday's sends it to the DLQ when its effect is already done.
        if (!processedMessages.claim(event.messageId(), event.type(), event.subject(), event.sequence())) {
            log.atInfo()
                    .addKeyValue("event", "consumer.duplicate")
                    .addKeyValue("eventType", event.type())
                    .addKeyValue("subject", event.subject())
                    .addKeyValue("messageId", event.messageId())
                    .log("Duplicate message: acknowledged without reprocessing");
            return EventProcessingOutcome.DUPLICATE;
        }

        // 2. Validate. What cannot be processed goes to the DLQ without retries.
        reject(event);

        // 3. Detect disorder BEFORE writing the effect, so that the sequence
        //    of this message does not count as "already applied".
        long lastApplied = processedMessages.lastAppliedSequence(event.subject(), event.messageId());
        boolean outOfOrder = lastApplied != Long.MIN_VALUE && event.sequence() < lastApplied;

        // 4. The effect.
        notificationDeliveries.deliver(new NotificationDelivery(
                event.messageId(),
                event.type(),
                event.subject(),
                event.userId(),
                event.sequence(),
                event.occurredAt()));

        // The payload is not logged at INFO: it carries route and travel date,
        // which tied to a user are personal data. What stays here is type,
        // subject and messageId, which is what is needed to operate.
        log.atInfo()
                .addKeyValue("event", "consumer.applied")
                .addKeyValue("eventType", event.type())
                .addKeyValue("subject", event.subject())
                .addKeyValue("messageId", event.messageId())
                .addKeyValue("sequence", event.sequence())
                .addKeyValue("userId", event.userId())
                .log("Event applied");

        if (outOfOrder) {
            // It is applied anyway and recorded. Discarding it would mean
            // losing a notification silently.
            log.atWarn()
                    .addKeyValue("event", "consumer.out_of_order")
                    .addKeyValue("eventType", event.type())
                    .addKeyValue("subject", event.subject())
                    .addKeyValue("messageId", event.messageId())
                    .addKeyValue("sequence", event.sequence())
                    .addKeyValue("lastAppliedSequence", lastApplied)
                    .log("Out-of-order event: applied anyway and recorded as an anomaly");
            return EventProcessingOutcome.APPLIED_OUT_OF_ORDER;
        }
        return EventProcessingOutcome.APPLIED;
    }

    /** What cannot be processed, early and with the reason attached. */
    private void reject(InboundEvent event) {
        if (!KNOWN_TYPES.contains(event.type())) {
            // An unknown type is not a poison message: it is a binding that is
            // too broad on the consumer side. It is discarded with its reason
            // instead of being retried forever.
            throw new UnprocessableEventException("Unknown event type: '%s'".formatted(event.type()));
        }
        if (event.schemaVersion() != SUPPORTED_SCHEMA_VERSION) {
            throw new UnprocessableEventException("Schema version %d not supported for '%s' (version %d is understood)"
                    .formatted(event.schemaVersion(), event.type(), SUPPORTED_SCHEMA_VERSION));
        }
        Duration age = Duration.between(event.occurredAt(), clock.instant());
        if (age.compareTo(FRESHNESS_WINDOW) > 0) {
            throw new UnprocessableEventException(
                    ("The fact '%s' of reservation %s happened %d h ago and exceeds the %d h window: "
                                    + "notifying it now is worse than not notifying it")
                            .formatted(event.type(), event.subject(), age.toHours(), FRESHNESS_WINDOW.toHours()));
        }
    }
}
