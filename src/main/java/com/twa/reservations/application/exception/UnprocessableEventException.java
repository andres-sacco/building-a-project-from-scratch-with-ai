package com.twa.reservations.application.exception;

/**
 * The received message cannot be processed and retrying it will not change
 * that: unknown type, a schema version this consumer does not understand,
 * missing required fields, a fact too old to notify.
 *
 * <p>It is the inbound counterpart of {@link EventPublishException}: what
 * arrives as this exception goes straight to the dead-letter queue without
 * using up retries, and any other failure is treated as transient.
 */
public class UnprocessableEventException extends ApplicationException {

    public UnprocessableEventException(String message) {
        super(message);
    }

    public UnprocessableEventException(String message, Throwable cause) {
        super(message, cause);
    }
}
