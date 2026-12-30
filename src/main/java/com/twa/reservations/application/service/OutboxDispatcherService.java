package com.twa.reservations.application.service;

import com.twa.reservations.application.exception.EventPublishException;
import com.twa.reservations.application.exception.EventPublisherUnavailableException;
import com.twa.reservations.application.outbox.OutboxDispatchResult;
import com.twa.reservations.application.outbox.OutboxFailure;
import com.twa.reservations.application.outbox.OutboxMessage;
import com.twa.reservations.application.port.in.DispatchPendingNotificationsUseCase;
import com.twa.reservations.application.port.out.EventOutboxPort;
import com.twa.reservations.application.port.out.EventPublisherPort;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;

/**
 * Outbox relay: takes the pending facts and publishes them.
 *
 * <p>It is the piece that makes the integration asynchronous: it runs outside
 * the thread that serves the user, so if the destination is slow or down the
 * reservations are not affected: the messages pile up in the outbox and are
 * retried.
 *
 * <p>Three rules, and all three are fixes for concrete defects:
 *
 * <ol>
 *   <li><b>An isolated failure does not stop the batch.</b> Each message is
 *       marked separately; the rest keep being attempted.</li>
 *   <li><b>Failures are classified.</b> {@link EventPublishException} is
 *       transient and is retried with backoff; any other exception is
 *       permanent and goes to the dead letter on the first attempt. The
 *       adapter classifies, because it is the only one that knows whether the
 *       error came from the broker or from the payload; here only the type of
 *       the exception is translated.</li>
 *   <li><b>Blocking is per reservation, not per batch.</b> If a message of a
 *       reservation fails, the ones that follow it <em>for that same
 *       reservation</em> are not published in this batch and go back to the
 *       pending state without using up an attempt. Without this, a creation
 *       that fails once and a cancellation that goes through produce "your
 *       reservation was cancelled" before "we registered your reservation".
 *       Global order is not promised (the consumer solves it with
 *       {@code sequence}) but the order of a single reservation is taken care
 *       of here, which is where it is cheap.</li>
 * </ol>
 *
 * <p>Delivery is <em>at-least-once</em>: the consumer has to deduplicate by
 * the message id, and it now receives that id because what crosses the port
 * is the whole {@link OutboxMessage} and not just the event.
 */
@Service
public class OutboxDispatcherService implements DispatchPendingNotificationsUseCase {

    private static final Logger log = LoggerFactory.getLogger(OutboxDispatcherService.class);

    /** Same key the HTTP filter uses: the trace is not broken at the relay. */
    private static final String MDC_CORRELATION_ID = "correlationId";

    /**
     * Log vocabulary of this class. Literals and not a constant from
     * {@code infrastructure.logging}: the application layer declares WHAT data
     * goes with the fact and imports nothing from the logging system (ArchUnit
     * checks it). That these names match the rest is guaranteed by the schema
     * test, not by an import.
     */
    private static final String EVENT = "event";

    private final EventOutboxPort eventOutbox;
    private final EventPublisherPort eventPublisher;

    public OutboxDispatcherService(EventOutboxPort eventOutbox, EventPublisherPort eventPublisher) {
        this.eventOutbox = Objects.requireNonNull(eventOutbox);
        this.eventPublisher = Objects.requireNonNull(eventPublisher);
    }

    @Override
    public OutboxDispatchResult dispatchPending(int batchSize) {
        if (batchSize <= 0) {
            throw new IllegalArgumentException("The batch size must be positive");
        }
        return dispatch(eventOutbox.pollPending(batchSize), false);
    }

    /**
     * {@inheritDoc}
     *
     * <p>There is only one difference from a normal dispatch, and it is the one
     * that matters: if the publication fails, the message is
     * <strong>released</strong> instead of having the attempt counted. A probe
     * exists to find out whether the destination came back, not to deliver;
     * charging the attempt to the message that had the bad luck of being
     * chosen brings it closer to the dead letter because of a problem that is
     * not its own. With a small backlog (five messages in the early morning),
     * without this each one would exhaust its limit in less than an hour and
     * die anyway, which is exactly what the circuit was meant to prevent.
     */
    @Override
    public OutboxDispatchResult dispatchProbe() {
        return dispatch(eventOutbox.pollProbe(), true);
    }

    private OutboxDispatchResult dispatch(List<OutboxMessage> claimed, boolean probe) {
        if (claimed.isEmpty()) {
            return OutboxDispatchResult.EMPTY;
        }

        int dispatched = 0;
        int failed = 0;
        Set<String> blockedSubjects = new HashSet<>();
        List<String> deferred = new ArrayList<>();
        boolean publisherDown = false;

        for (OutboxMessage message : claimed) {
            if (publisherDown || blockedSubjects.contains(message.subject())) {
                deferred.add(message.id());
                continue;
            }
            Outcome outcome = publish(message, probe);
            switch (outcome) {
                case DISPATCHED -> dispatched++;
                case FAILED -> {
                    failed++;
                    blockedSubjects.add(message.subject());
                }
                case NOT_ATTEMPTED -> {
                    // The publisher reported that the destination is down: it
                    // never got to try. The whole batch stops here, because the
                    // remaining ones would get the same answer, and none of
                    // them uses up an attempt.
                    publisherDown = true;
                    deferred.add(message.id());
                }
            }
        }

        if (!deferred.isEmpty()) {
            // No attempt used up: they did not fail. Either they are waiting
            // for the previous message of their reservation to go out, or they
            // were not even attempted because the destination is down, or they
            // were a probe that did not succeed.
            //
            // At DEBUG and not INFO: the number already travels as the
            // 'deferred' field in the tick line, and at INFO it was two lines
            // per round for the same data (2,160 per hour during a broker
            // outage).
            eventOutbox.release(deferred);
            log.atDebug()
                    .addKeyValue(EVENT, "outbox.deferred")
                    .addKeyValue("deferred", deferred.size())
                    .addKeyValue("publisherDown", publisherDown)
                    .log("Messages released without using up an attempt");
        }

        log.atDebug()
                .addKeyValue(EVENT, "outbox.batch")
                .addKeyValue("probe", probe)
                .addKeyValue("dispatched", dispatched)
                .addKeyValue("failed", failed)
                .addKeyValue("deferred", deferred.size())
                .log("Outbox batch dispatched");
        return new OutboxDispatchResult(dispatched, failed, deferred.size());
    }

    private enum Outcome {
        /** Published and confirmed by the destination. */
        DISPATCHED,
        /** It was attempted and failed: the attempt counts. */
        FAILED,
        /** It was not even attempted, or it was a probe. The attempt does NOT count. */
        NOT_ATTEMPTED
    }

    private Outcome publish(OutboxMessage message, boolean probe) {
        // The correlation id of the request that originated the fact is
        // restored here: without this the trace breaks right at the jump from
        // synchronous to asynchronous, which is where it is hardest to rebuild
        // by hand.
        //
        // The previous one is SAVED and restored on the way out, instead of
        // being removed. It is finding 10 of the audit: with 'remove', after
        // the first message the relay run's id was left empty and the rest of
        // the round (including the INFO tick line) went out without any.
        Map<String, String> previous = MDC.getCopyOfContextMap();
        boolean correlated = message.correlationId() != null;
        if (correlated) {
            MDC.put(MDC_CORRELATION_ID, message.correlationId());
        }
        try {
            eventPublisher.publish(message);
            eventOutbox.markDispatched(message.id());
            return Outcome.DISPATCHED;
        } catch (EventPublisherUnavailableException e) {
            // The publisher knows the destination is down and did not even try.
            // It is the difference between "the message will arrive late" and
            // "the message is one attempt closer to the dead letter".
            //
            // At DEBUG and not INFO: during a broker outage this is one line
            // per message of the batch, every five seconds. That the
            // destination is missing is known from the circuit transition,
            // which is logged once, and from the outbox lag, which is what
            // alerts.
            log.atDebug()
                    .addKeyValue(EVENT, "outbox.not_attempted")
                    .addKeyValue("eventType", message.type())
                    .addKeyValue("messageId", message.id())
                    .log("Publishing was not attempted: the destination is unavailable");
            return Outcome.NOT_ATTEMPTED;
        } catch (EventPublishException e) {
            if (probe) {
                // A probe is not a delivery attempt: the message goes back as
                // it was and the circuit already learned about the failure.
                log.atDebug()
                        .addKeyValue(EVENT, "outbox.probe")
                        .addKeyValue("eventType", message.type())
                        .addKeyValue("messageId", message.id())
                        .addKeyValue("outcome", "failed")
                        .log("The probe did not succeed: released without using up an attempt");
                return Outcome.NOT_ATTEMPTED;
            }
            log.atWarn()
                    .addKeyValue(EVENT, "outbox.publish_failed")
                    .addKeyValue("eventType", message.type())
                    .addKeyValue("messageId", message.id())
                    .addKeyValue("subject", message.subject())
                    .addKeyValue("attempt", message.attempts() + 1)
                    .addKeyValue("failure", "transient")
                    .addKeyValue("exception.class", e.getClass().getSimpleName())
                    .log("Transient failure publishing the message");
            eventOutbox.markFailed(message.id(), e.getMessage(), OutboxFailure.TRANSIENT);
            return Outcome.FAILED;
        } catch (RuntimeException e) {
            // Permanent: insisting does not change the result. It goes to the
            // dead letter now and not after burning five dispatcher attempts.
            //
            // The CLASS of the exception is written and not its toString(): the
            // message of a JPA or PostgreSQL exception carries the bound
            // values, which is finding 4 of the audit. The last_error column of
            // the row does keep the detail: it is our database, not the logging
            // SaaS.
            log.atError()
                    .addKeyValue(EVENT, "outbox.dead_lettered")
                    .addKeyValue("eventType", message.type())
                    .addKeyValue("messageId", message.id())
                    .addKeyValue("subject", message.subject())
                    .addKeyValue("failure", "permanent")
                    .addKeyValue("exception.class", e.getClass().getSimpleName())
                    .log("Permanent failure publishing: goes to the producer dead letter without retries");
            eventOutbox.markFailed(message.id(), e.toString(), OutboxFailure.PERMANENT);
            return Outcome.FAILED;
        } finally {
            if (correlated) {
                restoreMdc(previous);
            }
        }
    }

    /**
     * Returns the MDC to the state it was in before publishing this message.
     *
     * <p>{@code setContextMap(null)} throws {@code IllegalArgumentException},
     * so the "there was nothing" case is written by hand.
     */
    private static void restoreMdc(Map<String, String> previous) {
        if (previous == null || previous.isEmpty()) {
            MDC.remove(MDC_CORRELATION_ID);
        } else {
            MDC.setContextMap(previous);
        }
    }
}
