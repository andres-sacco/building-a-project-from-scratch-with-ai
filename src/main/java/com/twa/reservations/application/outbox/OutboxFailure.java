package com.twa.reservations.application.outbox;

/**
 * Nature of a publishing failure: it decides whether the message is retried or
 * given up as dead.
 *
 * <p>The classification is done by the <em>adapter</em>, not by the
 * dispatcher: the only one that knows whether the {@code 503} comes from the
 * broker or whether the payload does not serialize is whoever talks to the
 * broker. The dispatcher only translates the exception it received into one of
 * these two values.
 *
 * <p>Without this distinction both cases go down the same path and both hurt:
 * a poison message burns all its attempts for nothing, and a broker that is
 * down for ten minutes sends to the dead letter messages whose failure was
 * 100% recoverable.
 */
public enum OutboxFailure {

    /** The destination may come back: it is retried with exponential backoff and jitter. */
    TRANSIENT,

    /**
     * Insisting will not change the result (payload that does not serialize,
     * unknown type, message that cannot be routed because a binding is
     * missing). It goes to the dead letter on the first attempt.
     */
    PERMANENT
}
