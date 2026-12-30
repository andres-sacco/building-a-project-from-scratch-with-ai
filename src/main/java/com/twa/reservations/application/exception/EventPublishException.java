package com.twa.reservations.application.exception;

/**
 * <b>Transient</b> failure publishing an event: the destination may come back,
 * so the message is retried with backoff.
 *
 * <p>The type of the exception <em>is</em> the classification, and that is why
 * it matters: the dispatcher retries what arrives as an
 * {@code EventPublishException} and sends anything else to the dead letter on
 * the first attempt. The adapter decides, because it is the only one that
 * knows whether the error came from the broker or from the payload.
 *
 * <p>It never reaches the API client: publishing happens outside the
 * reservation operation.
 */
public class EventPublishException extends ApplicationException {

    public EventPublishException(String message, Throwable cause) {
        super(message, cause);
    }

    public EventPublishException(String message) {
        super(message);
    }
}
