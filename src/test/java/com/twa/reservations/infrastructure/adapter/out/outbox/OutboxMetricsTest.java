package com.twa.reservations.infrastructure.adapter.out.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;

/**
 * A gauge cannot claim what it cannot verify.
 *
 * <h2>Finding 15, the most dangerous one on the list</h2>
 * The outbox gauges returned {@code OutboxStats.EMPTY} —that is, zeros—
 * when the database did not answer. The two alerts that depend on them
 * —{@code reservations_outbox_lag > 300} (P1) and
 * {@code increase(reservations_outbox_dead[30m]) > 0}— failed silently
 * <b>in the very failure mode they exist to catch</b>: with the database down
 * the lag does not go up, it freezes or drops to zero, and a zero on a
 * dashboard with an alert on {@code > 0} is a false, reassuring statement.
 *
 * <p>The repository already knew the rule and applied it in the other gauge:
 * {@code RabbitDeadLetterQueue.depth()} returns {@code -1} with the broker down
 * and its comment explains exactly this. What was missing was applying it here.
 */
@DisplayName("Outbox gauges")
class OutboxMetricsTest {

    private static final OutboxStats HEALTHY = new OutboxStats(12, 3, Duration.ofSeconds(42), 500);

    /**
     * The binder is kept in a field on purpose: Micrometer holds a WEAK
     * reference to the gauge object, and without this the garbage collector
     * takes it in the middle of the test and the series return NaN. In the
     * application it is a context bean, so the problem does not exist.
     */
    private OutboxMetrics metrics;

    @Test
    @DisplayName("with a healthy database it publishes the values read")
    void publishesRealValuesWhenTheDatabaseAnswers() {
        MeterRegistry registry = new SimpleMeterRegistry();
        metrics = new OutboxMetrics(stubOutbox(new AtomicBoolean(true)), () -> 7L, Duration.ZERO);
        metrics.bindTo(registry);

        assertThat(gauge(registry, OutboxMetrics.PENDING)).isEqualTo(12.0);
        assertThat(gauge(registry, OutboxMetrics.DEAD)).isEqualTo(3.0);
        assertThat(gauge(registry, OutboxMetrics.LAG)).isEqualTo(42.0);
        assertThat(gauge(registry, OutboxMetrics.RETAINED)).isEqualTo(500.0);
        assertThat(gauge(registry, OutboxMetrics.DLQ_DEPTH)).isEqualTo(7.0);
    }

    @Test
    @DisplayName("with the database down it returns the sentinel and NOT zero")
    void returnsTheSentinelWhenTheDatabaseIsDown() {
        MeterRegistry registry = new SimpleMeterRegistry();
        AtomicBoolean readable = new AtomicBoolean(true);
        metrics = new OutboxMetrics(stubOutbox(readable), () -> 7L, Duration.ZERO);
        metrics.bindTo(registry);

        // First healthy read: the snapshot gets cached, which is precisely the
        // frozen value that used to keep being published as if it were real.
        assertThat(gauge(registry, OutboxMetrics.LAG)).isEqualTo(42.0);

        readable.set(false);

        assertThat(gauge(registry, OutboxMetrics.LAG))
                .withFailMessage("With the database down the lag has to say \"I don't know\", not \"zero\": "
                        + "a zero silences alert 4 exactly when it has to wake up")
                .isEqualTo(-1.0);
        assertThat(gauge(registry, OutboxMetrics.PENDING)).isEqualTo(-1.0);
        assertThat(gauge(registry, OutboxMetrics.DEAD)).isEqualTo(-1.0);
        assertThat(gauge(registry, OutboxMetrics.RETAINED)).isEqualTo(-1.0);
    }

    @Test
    @DisplayName("and counts the failure, because a blind metric is an incident in itself")
    void countsTheReadFailure() {
        MeterRegistry registry = new SimpleMeterRegistry();
        AtomicBoolean readable = new AtomicBoolean(false);
        metrics = new OutboxMetrics(stubOutbox(readable), () -> 7L, Duration.ZERO);
        metrics.bindTo(registry);

        gauge(registry, OutboxMetrics.LAG);

        // This is rule 9 of docker/prometheus/rules/reservations.yml: while
        // this counter grows, alerts 4 and 5 are blind and we need to know it
        // explicitly, not infer it from a gauge that does not move.
        assertThat(registry.find(OutboxMetrics.READ_ERRORS).counter())
                .isNotNull()
                .satisfies(counter -> assertThat(counter.count()).isPositive());
    }

    @Test
    @DisplayName("recovers on its own when the database comes back")
    void recoversWhenTheDatabaseComesBack() {
        MeterRegistry registry = new SimpleMeterRegistry();
        AtomicBoolean readable = new AtomicBoolean(false);
        metrics = new OutboxMetrics(stubOutbox(readable), () -> 7L, Duration.ZERO);
        metrics.bindTo(registry);

        assertThat(gauge(registry, OutboxMetrics.LAG)).isEqualTo(-1.0);
        readable.set(true);
        assertThat(gauge(registry, OutboxMetrics.LAG)).isEqualTo(42.0);
    }

    private static double gauge(MeterRegistry registry, String name) {
        Gauge gauge = registry.find(name).gauge();
        assertThat(gauge)
                .withFailMessage("The gauge '%s' was not published", name)
                .isNotNull();
        return gauge.value();
    }

    /** An outbox that answers or fails depending on the switch. */
    private static OutboxAdmin stubOutbox(AtomicBoolean readable) {
        return new OutboxAdmin() {
            @Override
            public OutboxStats stats() {
                if (!readable.get()) {
                    throw new QueryTimeoutException("the database did not answer");
                }
                return HEALTHY;
            }

            @Override
            public List<DeadOutboxMessage> deadLetter(int limit) {
                return List.of();
            }

            @Override
            public boolean replay(String messageId) {
                return false;
            }

            @Override
            public int replayAll() {
                return 0;
            }

            @Override
            public int purgeDispatchedBefore(Instant limit) {
                return 0;
            }
        };
    }
}
