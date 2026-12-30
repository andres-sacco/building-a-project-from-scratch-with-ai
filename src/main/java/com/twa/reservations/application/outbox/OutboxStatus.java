package com.twa.reservations.application.outbox;

/** State of an outbox message. */
public enum OutboxStatus {

    /** Waiting to be sent, or to be retried when {@code next_attempt_at} is due. */
    PENDING,

    /**
     * Claimed by a dispatcher and not resolved yet.
     *
     * <p>It exists so that the claim is explicit: {@code pollPending} no longer
     * returns messages without marking them, so two concurrent dispatchers
     * (the {@code @Scheduled} one and the replay from the management endpoint,
     * for example) cannot take the same message. The claim has a
     * <em>lease</em>: if the process dies in this state, the message becomes
     * eligible again when the lease expires.
     */
    IN_FLIGHT,

    /** Published successfully and confirmed by the broker. */
    DISPATCHED,

    /**
     * Producer dead letter: it could not be published.
     *
     * <p>Unlike before, it is not a state nobody finds out about. It has a
     * metric ({@code reservations.outbox.dead}, which alerts when &gt; 0),
     * listing and reprocessing in the {@code outbox} endpoint of the management
     * port.
     *
     * <p>It is the <em>producer</em> dead letter, different from the consumer
     * DLQ in the broker: one says "we could not publish" and the other "they
     * could not process". If what is down is the broker, a dead letter inside
     * the broker is unreachable exactly when it is needed.
     */
    FAILED
}
