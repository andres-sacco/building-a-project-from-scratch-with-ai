package com.twa.reservations.infrastructure.adapter.out.outbox;

import java.time.Instant;
import java.util.List;

/**
 * Management operations on the outbox: inspect the dead letter and put
 * messages back in the queue.
 *
 * <p>It is separate from {@code EventOutboxPort} because it is not an
 * application port: no use case requeues messages by hand. It is the
 * operator's tool, the management port endpoint consumes it, and that is why
 * it lives in infrastructure, on the same side as whoever uses it.
 *
 * <p>Without this, {@code FAILED} is a terminal state nobody finds out about:
 * the notification is not only lost, there is no way to know it was lost or to
 * resend it after fixing the cause.
 */
public interface OutboxAdmin {

    /** Outbox metrics in a single query. */
    OutboxStats stats();

    /**
     * Messages in the dead letter, from newest to oldest.
     *
     * <p>It does not return the payload: it carries route and travel date tied
     * to a user, and the dead letter listing is viewed from a console. To see
     * the content you have to query the table, which is a deliberate decision
     * and not an oversight.
     */
    List<DeadOutboxMessage> deadLetter(int limit);

    /**
     * Returns the message to {@code PENDING} with zero attempts and eligible
     * immediately.
     *
     * @return {@code true} if there was a dead message with that id
     */
    boolean replay(String messageId);

    /** Requeues the whole dead letter. @return how many messages came back */
    int replayAll();

    /** Deletes the dispatched messages older than the limit. @return deleted rows */
    int purgeDispatchedBefore(Instant limit);

    /**
     * Dead message, in the shape the management endpoint shows it.
     *
     * @param id         idempotency key; it is what is passed to the replay
     * @param type       type of the fact
     * @param subject    reservation it refers to
     * @param attempts   attempts used
     * @param enqueuedAt when it was enqueued
     * @param failedAt   when it was declared dead
     * @param lastError  last error, truncated
     */
    record DeadOutboxMessage(
            String id,
            String type,
            String subject,
            long sequence,
            int attempts,
            Instant enqueuedAt,
            Instant failedAt,
            String lastError) {}
}
