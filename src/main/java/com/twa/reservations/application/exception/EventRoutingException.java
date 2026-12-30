package com.twa.reservations.application.exception;

/**
 * The broker accepted the message and returned it: there is no queue bound to
 * that routing key.
 *
 * <p>It is kept apart from {@link EventPublishException} because they are two
 * different failures that the port used to make indistinguishable. A
 * {@code nack} or a confirm that never arrives is the broker having a problem:
 * transient, on its side, and they count for the circuit. A returned message
 * is a missing binding: a topology error that is <em>ours</em>, permanent
 * until someone fixes it, and it cannot open the circuit (that would stop the
 * delivery of every other event, which was going out fine).
 *
 * <p>It is still retryable by the outbox: the binding may show up. What it
 * does not do is count toward the broker's health.
 */
public class EventRoutingException extends EventPublishException {

    public EventRoutingException(String message) {
        super(message);
    }

    public EventRoutingException(String message, Throwable cause) {
        super(message, cause);
    }
}
