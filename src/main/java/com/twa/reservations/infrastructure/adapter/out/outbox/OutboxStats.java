package com.twa.reservations.infrastructure.adapter.out.outbox;

import java.time.Duration;

/**
 * Snapshot of the outbox for the metrics.
 *
 * <p>The three operational questions in a single trip to the database: how
 * many are waiting, how long the oldest one has been stuck and how many ended
 * up dead. They are read together because they are queried together, and in a
 * single query so as not to pay three on every scrape of the metrics
 * collector.
 *
 * @param pending  pending or claimed messages
 * @param dead     messages in the producer dead letter. Alert on &gt; 0
 * @param lag      {@code now - min(enqueued_at)} of the pending ones: how long
 *                 a notification takes since the fact happened. It is the
 *                 number that matters, much more than the count
 * @param dispatched dispatched messages not purged yet
 */
public record OutboxStats(long pending, long dead, Duration lag, long dispatched) {

    public static final OutboxStats EMPTY = new OutboxStats(0, 0, Duration.ZERO, 0);
}
