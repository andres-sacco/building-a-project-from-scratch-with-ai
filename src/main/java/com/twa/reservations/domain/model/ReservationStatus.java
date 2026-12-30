package com.twa.reservations.domain.model;

/**
 * States of a reservation, the same as the {@code CHECK} in the data model.
 *
 * <p>The mapping to the values of the {@code reservation.status} column
 * (PENDING / CONFIRMED / CANCELLED) is resolved by the persistence adapter:
 * the domain is not tied to the database literals.
 */
public enum ReservationStatus {

    /** Reservation created, not confirmed yet. It is the initial state. */
    PENDING,

    /** Reservation confirmed and in effect. */
    CONFIRMED,

    /** Reservation cancelled; the record is kept for traceability. */
    CANCELLED;

    /** {@code true} if the reservation is still alive and accepts operations. */
    public boolean isActive() {
        return this != CANCELLED;
    }
}
