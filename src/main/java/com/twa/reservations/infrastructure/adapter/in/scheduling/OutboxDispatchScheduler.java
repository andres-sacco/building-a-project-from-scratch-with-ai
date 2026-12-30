package com.twa.reservations.infrastructure.adapter.in.scheduling;

import com.twa.reservations.application.outbox.OutboxDispatchResult;
import com.twa.reservations.application.port.in.DispatchPendingNotificationsUseCase;
import com.twa.reservations.infrastructure.config.OutboxProperties;
import com.twa.reservations.infrastructure.logging.LogFields;
import com.twa.reservations.infrastructure.logging.MdcTaskDecorator;
import com.twa.reservations.infrastructure.logging.Throwables;
import com.twa.reservations.infrastructure.resilience.Circuit;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Triggers the outbox relay every few seconds.
 *
 * <p>It checks the state of the broker circuit <strong>before</strong>
 * working, and that is not redundant with the decorator that already checks
 * it per message. Without this gate, the circuit would save the seconds of
 * connect + confirm per message, but the relay would still claim the whole
 * batch from the database only to discard it: one transaction, fifty rows
 * updated to {@code IN_FLIGHT} and another fifty released, every five seconds,
 * for the whole outage.
 *
 * <table>
 *   <caption>What the tick does depending on the circuit state</caption>
 *   <tr><th>State</th><th>Tick</th></tr>
 *   <tr><td>{@code CLOSED}</td><td>Normal batch</td></tr>
 *   <tr><td>{@code OPEN}</td><td>Not triggered: it neither queries the database nor touches the broker</td></tr>
 *   <tr><td>{@code HALF_OPEN}</td><td>A probe: one random message, without spending its attempt</td></tr>
 * </table>
 *
 * <p>Without a configured circuit (or with the circuit turned off) the gate
 * does not exist and the behavior is the usual one.
 */
@Component
@ConditionalOnProperty(name = "reservations.outbox.dispatch-enabled", havingValue = "true", matchIfMissing = true)
public class OutboxDispatchScheduler {

    private static final Logger log = LoggerFactory.getLogger(OutboxDispatchScheduler.class);

    /** Ticks that were not triggered because the broker circuit was open. */
    public static final String SKIPPED = "reservations.outbox.dispatch.skipped";

    /** Probes triggered in half-open. */
    public static final String PROBES = "reservations.outbox.dispatch.probes";

    /**
     * How long a relay round takes.
     *
     * <p>The question it answers is "does the round fit comfortably in the 5 s
     * interval?", and the decision it enables is lowering the
     * {@code batch-size} <b>before</b> two rounds start overlapping. Without
     * it, the symptom arrives as outbox lag and the cause (a batch that takes
     * longer than its interval) cannot be told apart from a slow broker.
     */
    public static final String DISPATCH_DURATION = "reservations.outbox.dispatch.duration";

    /** Name of the task. It is the value of the tag and of the MDC key. */
    public static final String JOB = "outbox-relay";

    private final DispatchPendingNotificationsUseCase dispatchNotifications;
    private final OutboxProperties properties;
    private final Circuit brokerCircuit;
    private final Counter skipped;
    private final Counter probes;
    private final Timer duration;

    public OutboxDispatchScheduler(
            DispatchPendingNotificationsUseCase dispatchNotifications,
            OutboxProperties properties,
            Circuit brokerCircuit,
            MeterRegistry registry) {
        this.dispatchNotifications = Objects.requireNonNull(dispatchNotifications);
        this.properties = Objects.requireNonNull(properties);
        this.brokerCircuit = brokerCircuit;
        Objects.requireNonNull(registry, "The metrics registry is required");
        this.skipped = Counter.builder(SKIPPED)
                .description("Relay ticks skipped because the broker circuit was open")
                .register(registry);
        this.probes = Counter.builder(PROBES)
                .description("Relay probes against a broker believed to be recovered")
                .register(registry);
        this.duration = Timer.builder(DISPATCH_DURATION)
                .description("Duration of an outbox relay round")
                .register(registry);
    }

    @Scheduled(
            fixedDelayString = "${reservations.outbox.dispatch-interval:5s}",
            initialDelayString = "${reservations.outbox.dispatch-interval:5s}")
    public void dispatch() {
        // The scheduler decorator already set an id; here it is refined so
        // that it names this task. The decorator restores the MDC in its finally.
        String runId = MdcTaskDecorator.adopt(JOB);
        long startedAt = System.nanoTime();
        try {
            jitter();
            OutboxDispatchResult result = tick();
            duration.record(Duration.ofNanos(System.nanoTime() - startedAt));
            // 'dispatched + failed' and not 'total()'. Audit finding 28:
            // total() adds the deferred ones, so with the broker down and a
            // backlog this line came out on every round (720 per hour) to say
            // nothing happened. A round that only released messages did no
            // work; the number of deferred messages still travels as a field
            // when there was work.
            if (result.dispatched() + result.failed() > 0) {
                log.atInfo()
                        .addKeyValue(LogFields.EVENT, LogFields.OUTBOX_RELAY_TICK)
                        .addKeyValue(LogFields.JOB_RUN_ID, runId)
                        .addKeyValue(LogFields.DISPATCHED, result.dispatched())
                        .addKeyValue(LogFields.FAILED, result.failed())
                        .addKeyValue(LogFields.DEFERRED, result.deferred())
                        .addKeyValue(LogFields.DURATION_MS, (System.nanoTime() - startedAt) / 1_000_000L)
                        .log("Outbox dispatched");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            // If it propagates, Spring cancels the next runs of the task: the
            // relay would stay dead until the next restart.
            log.atError()
                    .addKeyValue(LogFields.EVENT, LogFields.OUTBOX_RELAY_TICK)
                    .addKeyValue(LogFields.JOB_RUN_ID, runId)
                    .addKeyValue(LogFields.OUTCOME, "error")
                    .addKeyValue(LogFields.EXCEPTION_CLASS, Throwables.rootClassOf(e))
                    .addKeyValue(LogFields.REASON, Throwables.reasonOf(e))
                    .setCause(e)
                    .log("Unexpected error dispatching the outbox");
        }
    }

    private OutboxDispatchResult tick() {
        if (brokerCircuit == null) {
            return dispatchNotifications.dispatchPending(properties.batchSize());
        }
        return switch (brokerCircuit.state()) {
            case OPEN, FORCED_OPEN -> {
                skipped.increment();
                // At DEBUG and not WARN: the transition was already logged once
                // when the circuit opened, and a WARN per tick during a one-hour
                // outage is 720 lines that say nothing new.
                log.atDebug()
                        .addKeyValue(LogFields.EVENT, LogFields.OUTBOX_RELAY_TICK)
                        .addKeyValue(LogFields.SKIP_REASON, "circuit_open")
                        .log("Relay tick skipped");
                yield OutboxDispatchResult.EMPTY;
            }
            case HALF_OPEN -> {
                probes.increment();
                yield dispatchNotifications.dispatchProbe();
            }
            default -> dispatchNotifications.dispatchPending(properties.batchSize());
        };
    }

    /**
     * Staggers the start of the tick across instances: without this, N
     * relays that started together query the database at the same instant
     * every five seconds and compete for the same rows.
     */
    private void jitter() throws InterruptedException {
        long spread = properties.dispatchInterval().toMillis() / 5;
        if (spread > 1) {
            Thread.sleep(ThreadLocalRandom.current().nextLong(spread));
        }
    }
}
