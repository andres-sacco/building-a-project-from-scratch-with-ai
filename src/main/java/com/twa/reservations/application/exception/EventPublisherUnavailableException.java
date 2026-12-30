package com.twa.reservations.application.exception;

/**
 * The publisher did not try to publish: we know the destination is down.
 *
 * <p>It is the translation, at the edge of the adapter, of the rejection by an
 * open circuit. The distinction matters and is the whole value of the circuit
 * on top of the outbox: a plain {@link EventPublishException} is an attempt
 * that failed and <strong>uses up one of the message's attempts</strong>; this
 * is an attempt that never happened, so the relay releases the message without
 * touching its counter and leaves it exactly where it was.
 *
 * <p>Without this distinction, a long broker outage burns the retry budget of
 * perfectly recoverable messages and sends them to the dead letter, which is
 * what separates "the notification arrived late" from "the notification has to
 * be resent by hand".
 */
public class EventPublisherUnavailableException extends EventPublishException {

    public EventPublisherUnavailableException(String message) {
        super(message);
    }

    public EventPublisherUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
