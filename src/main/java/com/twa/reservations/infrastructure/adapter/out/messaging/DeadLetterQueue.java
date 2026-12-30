package com.twa.reservations.infrastructure.adapter.out.messaging;

import java.util.List;

/**
 * <b>Consumer</b> dead letter: what arrived and could not be processed.
 *
 * <p>It is different from the producer dead letter ({@code outbox_message} in
 * {@code FAILED} status), which is why they are two separate things with two
 * separate metrics: one says "we could not publish" and the other "they could
 * not process". They are fixed in different places and by different people.
 * And if what is down is the broker, a dead letter <em>inside</em> the broker
 * is unreachable exactly when it is needed: that is why the producer one lives
 * in the database.
 *
 * <p>It is not an application port: no use case inspects a queue. It is the
 * operator's tool, the management port endpoint consumes it, and it lives in
 * infrastructure, on the same side as whoever uses it.
 */
public interface DeadLetterQueue {

    /**
     * How many messages there are. It is the metric that alerts on {@code > 0}.
     *
     * @return the depth, or {@code -1} if it could not be found out (no broker)
     */
    long depth();

    /**
     * Looks at the messages <b>without consuming them</b>.
     *
     * <p>It does not return the body: it carries route and travel date tied to
     * a user, and the DLQ content is treated as production data. For the body
     * you have to go into the broker console, which is a deliberate decision.
     */
    List<DeadLetter> peek(int limit);

    /**
     * Requeues the DLQ to the main queue, for use after fixing the cause.
     *
     * <p>Messages come back with their {@code messageId} intact: one that was
     * already applied is deduplicated on the other side and does not produce a
     * second effect. That is what makes reprocessing safe and not a gamble.
     *
     * @param max maximum number of messages to move
     * @return how many came back
     */
    int replay(int max);

    /**
     * A dead message, as the management endpoint shows it.
     *
     * @param messageId idempotency key
     * @param type      type of the fact
     * @param subject   reservation it refers to
     * @param attempts  retry rounds used
     * @param reason    why it ended up here
     */
    record DeadLetter(String messageId, String type, String subject, long sequence, int attempts, String reason) {}
}
