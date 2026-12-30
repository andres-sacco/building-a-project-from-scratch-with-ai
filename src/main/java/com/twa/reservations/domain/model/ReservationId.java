package com.twa.reservations.domain.model;

/**
 * Identifier of the reservation.
 *
 * <p>It is a {@code long} because the data model defines it as
 * {@code BIGSERIAL}: the database assigns it on insert. Before that moment the
 * reservation has no id, and that is represented with an
 * {@code Optional.empty()} in {@link Reservation#id()} instead of a hidden
 * zero or null.
 *
 * <p>To identify the reservation from the very beginning, and to keep a client
 * retry from creating a duplicate, there is {@link IdempotencyKey}, which is
 * generated in the application.
 */
public record ReservationId(long value) {

    public ReservationId {
        if (value <= 0) {
            throw new IllegalArgumentException("The reservation id must be positive");
        }
    }

    public static ReservationId of(long value) {
        return new ReservationId(value);
    }

    @Override
    public String toString() {
        return Long.toString(value);
    }
}
