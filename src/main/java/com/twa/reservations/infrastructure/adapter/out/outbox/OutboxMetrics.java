package com.twa.reservations.infrastructure.adapter.out.outbox;

import com.twa.reservations.infrastructure.logging.LogFields;
import com.twa.reservations.infrastructure.logging.Throwables;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;

/**
 * Gauges for the state of the outbox and of the consumer DLQ.
 *
 * <p>They are gauges and not counters because they describe a <b>depth</b>:
 * what matters is not how many messages went through but how many are waiting
 * and since when. It is the difference between "4,000 messages were
 * dispatched" and "4,000 are waiting and the oldest is 40 minutes old".
 *
 * <p>Published series:
 * <ul>
 *   <li>{@code reservations.outbox.pending}: how many are waiting. If it keeps
 *       growing, the destination is not accepting or the relay is not
 *       running;</li>
 *   <li>{@code reservations.outbox.lag} (seconds): {@code now - min(enqueued_at)}
 *       of the pending ones. <b>It is the number that matters:</b> how long a
 *       notification takes since the fact happened;</li>
 *   <li>{@code reservations.outbox.dead}: producer dead letter.
 *       <b>Alert on &gt; 0:</b> someone has to look at it and requeue;</li>
 *   <li>{@code reservations.outbox.dispatched.retained}: dispatched messages
 *       not purged yet, to see that the purge runs;</li>
 *   <li>{@code reservations.messaging.dlq.depth}: <b>consumer</b> dead letter,
 *       in the broker. <b>Alert on &gt; 0.</b></li>
 * </ul>
 *
 * <p>The two dead letters are measured separately on purpose: one says "we
 * could not publish" and the other "they could not process". They are fixed in
 * different places and by different people.
 *
 * <h2>A single query every few seconds</h2>
 * A gauge is evaluated on every collector scrape, and there are five series
 * over the same snapshot. The result is cached for
 * {@code reservations.outbox.metrics-cache} so monitoring does not turn into
 * load on the database. The window is configurable (and not a constant)
 * because the tests need to read the value at the instant and not the one
 * from five seconds ago.
 */
public class OutboxMetrics implements MeterBinder {

    private static final Logger log = LoggerFactory.getLogger(OutboxMetrics.class);

    public static final String PENDING = "reservations.outbox.pending";
    public static final String LAG = "reservations.outbox.lag";
    public static final String DEAD = "reservations.outbox.dead";
    public static final String RETAINED = "reservations.outbox.dispatched.retained";
    public static final String DLQ_DEPTH = "reservations.messaging.dlq.depth";

    /**
     * Failed reads of the outbox state.
     *
     * <p>It exists because a blind metric is an incident in itself: if this
     * counter grows, the five gauges below are returning the sentinel and
     * alerts 4 and 5 cannot fire. The eighth Prometheus rule watches this
     * counter, not the gauges.
     */
    public static final String READ_ERRORS = "reservations.outbox.metrics.errors";

    /**
     * "I don't know" sentinel.
     *
     * <p>It is finding 15, and the repository already knew the rule: the DLQ
     * {@code depth()} returns {@code -1} when the broker is down and its comment
     * explains why: "a zero would be a false statement, and on a dashboard that
     * alerts on {@code > 0} a false statement reassures". These gauges returned
     * {@code OutboxStats.EMPTY}, that is, zeros, with the database down: alert 4
     * ({@code lag > 300}, P1) and alert 5 ({@code increase(dead) > 0}) failed
     * silently <b>in the very failure mode they exist to catch</b>.
     */
    private static final long UNKNOWN = -1L;

    private final OutboxAdmin outbox;
    private final Supplier<Long> dlqDepth;
    private final Duration cacheTtl;
    private final AtomicReference<Snapshot> snapshot = new AtomicReference<>();
    private final AtomicBoolean readable = new AtomicBoolean(true);
    private final AtomicReference<Counter> readErrors = new AtomicReference<>();

    public OutboxMetrics(OutboxAdmin outbox, Supplier<Long> dlqDepth, Duration cacheTtl) {
        this.outbox = Objects.requireNonNull(outbox);
        this.dlqDepth = Objects.requireNonNull(dlqDepth);
        this.cacheTtl = Objects.requireNonNull(cacheTtl);
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        readErrors.set(Counter.builder(READ_ERRORS)
                .description("Failed reads of the outbox state: while it grows, "
                        + "the outbox gauges return the sentinel and the alerts are blind")
                .register(registry));

        io.micrometer.core.instrument.Gauge.builder(PENDING, this, m -> m.honest(OutboxStats::pending))
                .description("Outbox messages waiting to be published. -1 = could not be read")
                .register(registry);
        io.micrometer.core.instrument.Gauge.builder(
                        LAG, this, m -> m.honest(stats -> stats.lag().toMillis() / 1000.0))
                .baseUnit("seconds")
                .description("Age of the oldest pending message: the real delay of the "
                        + "notification. -1 = could not be read")
                .register(registry);
        io.micrometer.core.instrument.Gauge.builder(DEAD, this, m -> m.honest(OutboxStats::dead))
                .description("PRODUCER dead letter: messages that could not be published. "
                        + "Alert on > 0. -1 = could not be read")
                .register(registry);
        io.micrometer.core.instrument.Gauge.builder(RETAINED, this, m -> m.honest(OutboxStats::dispatched))
                .description("Messages already published and not purged yet. -1 = could not be read")
                .register(registry);
        io.micrometer.core.instrument.Gauge.builder(DLQ_DEPTH, this, m -> m.dlqDepth.get())
                .description("CONSUMER dead letter, in the broker. Alert on > 0. -1 = could not be read")
                .register(registry);
    }

    /**
     * A gauge that does not claim what it cannot verify.
     *
     * <p>It returns the value read, or {@code -1} if the last read failed. The
     * alternative (the last known value, or zero) is worse than not having the
     * metric: with the database down the lag does not go up, it freezes, and the
     * alert that exists to warn that notifications are not going out stays
     * quiet exactly when it needs to wake someone up.
     */
    private double honest(java.util.function.ToDoubleFunction<OutboxStats> field) {
        // Order matters: FIRST we read (which is what updates the "this
        // snapshot is verified" flag) and only then we decide whether the value
        // can be claimed. The other way around, the first failed read would
        // return the zero of OutboxStats.EMPTY, which is exactly the false
        // statement this method exists to avoid.
        OutboxStats stats = stats();
        return readable.get() ? field.applyAsDouble(stats) : UNKNOWN;
    }

    private OutboxStats stats() {
        Snapshot current = snapshot.get();
        long now = System.nanoTime();
        if (current != null && now - current.takenAt() < cacheTtl.toNanos()) {
            return current.stats();
        }
        try {
            OutboxStats fresh = outbox.stats();
            snapshot.set(new Snapshot(fresh, now));
            readable.set(true);
            return fresh;
        } catch (DataAccessException e) {
            // Monitoring must not break the whole scrape, and it must not lie
            // either: the snapshot is marked as unverified (the gauges go to
            // -1) and the failure is counted, which is what rule 8 alerts on.
            readable.set(false);
            Counter counter = readErrors.get();
            if (counter != null) {
                counter.increment();
            }
            log.atWarn()
                    .addKeyValue(LogFields.EVENT, "outbox.metrics_unreadable")
                    .addKeyValue(LogFields.EXCEPTION_CLASS, Throwables.rootClassOf(e))
                    .addKeyValue(LogFields.REASON, Throwables.reasonOf(e))
                    .log("Could not read the outbox metrics: the gauges switch to the sentinel");
            return current != null ? current.stats() : OutboxStats.EMPTY;
        }
    }

    private record Snapshot(OutboxStats stats, long takenAt) {}
}
