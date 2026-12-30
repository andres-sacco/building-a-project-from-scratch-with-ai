package com.twa.reservations.application.exception;

import com.twa.reservations.domain.model.IdempotencyKey;

/**
 * A reservation with that idempotency key already exists.
 *
 * <p>The persistence adapter throws it when the database rejects the
 * {@code INSERT} because of the {@code UNIQUE} on {@code idempotency_key}. It
 * happens when two requests with the same key arrive at the same time: the one
 * that loses the race gets this exception, and the use case responds with the
 * reservation that won. That is why it does not usually reach the client.
 */
public class DuplicateReservationException extends ApplicationException {

    private final IdempotencyKey idempotencyKey;

    public DuplicateReservationException(IdempotencyKey idempotencyKey, Throwable cause) {
        super("A reservation with idempotency key %s already exists".formatted(idempotencyKey), cause);
        this.idempotencyKey = idempotencyKey;
    }

    public IdempotencyKey idempotencyKey() {
        return idempotencyKey;
    }
}
