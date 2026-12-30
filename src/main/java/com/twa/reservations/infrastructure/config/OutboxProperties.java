package com.twa.reservations.infrastructure.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Parameters of the outbox relay.
 *
 * <p>{@code dispatch-enabled} and {@code purge-cron} are read directly by the
 * trigger's annotations, because they are evaluated before this bean exists.
 * {@code dispatch-interval} is declared here <em>in addition</em> to the
 * {@code @Scheduled}: the trigger needs the value to compute its jitter, and a
 * duplicated constant would be one that drifts.
 *
 * <h2>Why there is a time ceiling in addition to an attempt limit</h2>
 * Counting only attempts describes a long transient failure badly: with
 * exponential backoff, five attempts run out in minutes and a half-hour
 * broker outage sends to the dead letter messages whose failure was
 * recoverable. With only a time ceiling, on the other hand, a poison message
 * would be retried for hours. Both are used and whichever comes first wins.
 *
 * @param dispatchInterval how often the relay runs. The trigger's jitter is
 *                       drawn over a fraction of this value
 * @param batchSize      messages per relay run
 * @param maxAttempts    attempt limit before the dead letter
 * @param retryCeiling   maximum age in retries; past it the message goes to
 *                       the dead letter even if it has attempts left
 * @param initialBackoff wait of the first retry; it doubles on each one
 * @param maxBackoff     ceiling of the wait. Without it the exponential
 *                       progression becomes absurd. The jitter is drawn over
 *                       the computed value, so that N instances do not all
 *                       retry at the same instant against a destination that
 *                       is already down
 * @param claimLease     how long a claim is valid. If the process dies holding
 *                       the message, it becomes eligible again when it
 *                       expires: it is what keeps a crash from leaving
 *                       messages stuck
 * @param retention      how long dispatched messages are kept before purging
 * @param metricsCache   how long a snapshot of the outbox is valid for the
 *                       gauges. A gauge is evaluated on every scrape of the
 *                       collector and there are five series over the same
 *                       snapshot: without this window, monitoring becomes load
 *                       on the database. At zero every read queries, which is
 *                       what the tests need
 */
@ConfigurationProperties(prefix = "reservations.outbox")
public record OutboxProperties(
        Duration dispatchInterval,
        int batchSize,
        int maxAttempts,
        Duration retryCeiling,
        Duration initialBackoff,
        Duration maxBackoff,
        Duration claimLease,
        Duration retention,
        Duration metricsCache) {

    public OutboxProperties {
        if (dispatchInterval == null || dispatchInterval.isNegative() || dispatchInterval.isZero()) {
            dispatchInterval = Duration.ofSeconds(5);
        }
        if (batchSize <= 0) {
            batchSize = 50;
        }
        if (maxAttempts <= 0) {
            // Eighty and not ten. With initial-backoff 5 s, max-backoff 5 m
            // and ten attempts, the ten ran out in 20 minutes of wall clock
            // and the six-hour ceiling never took part: two numbers that said
            // different things, and the one in charge was the one that did
            // NOT describe the intent. Now the time ceiling is in charge (it
            // is the one that expresses "six hours retrying is a problem that
            // already has an owner") and max-attempts goes back to being what
            // its javadoc said: the safety net in case the backoff is
            // misconfigured.
            maxAttempts = 80;
        }
        if (retryCeiling == null || retryCeiling.isNegative() || retryCeiling.isZero()) {
            retryCeiling = Duration.ofHours(6);
        }
        if (initialBackoff == null || initialBackoff.isNegative() || initialBackoff.isZero()) {
            initialBackoff = Duration.ofSeconds(5);
        }
        if (maxBackoff == null || maxBackoff.compareTo(initialBackoff) < 0) {
            maxBackoff = Duration.ofMinutes(5);
        }
        if (claimLease == null || claimLease.isNegative() || claimLease.isZero()) {
            claimLease = Duration.ofMinutes(2);
        }
        if (retention == null || retention.isNegative() || retention.isZero()) {
            retention = Duration.ofDays(7);
        }
        if (metricsCache == null || metricsCache.isNegative()) {
            metricsCache = Duration.ofSeconds(5);
        }
    }

    /**
     * How much wall-clock time {@code max-attempts} retries cover with this
     * backoff, in the worst case.
     *
     * <p>It is the number that was needed for the two cutoffs to be
     * consistent. If it is less than {@code retry-ceiling}, the time ceiling
     * is dead configuration: {@code max-attempts} always wins. A test compares
     * them and fails when they diverge.
     */
    public Duration worstCaseRetryWindow() {
        Duration total = Duration.ZERO;
        long millis = initialBackoff.toMillis();
        for (int attempt = 1; attempt < maxAttempts; attempt++) {
            total = total.plusMillis(Math.min(millis, maxBackoff.toMillis()));
            if (millis < maxBackoff.toMillis()) {
                millis *= 2;
            }
        }
        return total;
    }

    /**
     * A copy with the claim lease raised to {@code floor}.
     *
     * <p>The lease has to be longer than the worst case of a tick, or the
     * claim expires while the batch is still being published and another
     * instance re-claims messages in flight. With batches of 50 and a
     * {@code confirm-timeout} of 5 s, that worst case is more than four
     * minutes against a broker that accepts and does not confirm: the
     * two-minute lease there was was half as long as needed. It is derived
     * from {@code batch-size × confirm-timeout} instead of being a standalone
     * constant that someone has to remember to raise.
     */
    public OutboxProperties withClaimLeaseAtLeast(Duration floor) {
        if (floor == null || claimLease.compareTo(floor) >= 0) {
            return this;
        }
        return new OutboxProperties(
                dispatchInterval,
                batchSize,
                maxAttempts,
                retryCeiling,
                initialBackoff,
                maxBackoff,
                floor,
                retention,
                metricsCache);
    }
}
