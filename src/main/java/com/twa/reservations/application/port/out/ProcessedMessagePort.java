package com.twa.reservations.application.port.out;

/**
 * Record of the messages the consumer already applied: the deduplication.
 *
 * <p>It is the mandatory counterpart of <em>at-least-once</em>. Duplicate
 * delivery is not a transport failure, it is its normal mode of operation: a
 * lost ack, a relay retry, a redelivery after the consumer died before
 * acknowledging. Without this table, each of those cases is one extra "your
 * reservation was confirmed" to the same user.
 */
public interface ProcessedMessagePort {

    /**
     * Claims the message for this processing.
     *
     * @return {@code true} if it is the first time this id is seen (it has to
     *         be processed); {@code false} if it was already applied and there
     *         is nothing to do but acknowledge it
     */
    boolean claim(String messageId, String type, String subject, long sequence);

    /**
     * Highest {@code sequence} already applied for that reservation, not
     * counting the message in progress, or {@link Long#MIN_VALUE} if there is
     * none.
     *
     * <p>The exclusion is not a detail: {@link #claim} already left the row of
     * this message, so without excluding it the comparison would be against
     * itself and it would never detect disorder.
     *
     * <p>It is queried to <b>detect</b> disorder and record it, never to
     * discard. Discarding a message for carrying a lower {@code sequence}
     * would erase legitimate events that arrived out of order (which is what
     * the relay backoff and the retry cycle produce by design) and it would do
     * so silently, because for the broker the message was processed fine.
     */
    long lastAppliedSequence(String subject, String excludingMessageId);

    /** Deletes the records older than the limit. It is the retention window. */
    int purgeProcessedBefore(java.time.Instant limit);
}
