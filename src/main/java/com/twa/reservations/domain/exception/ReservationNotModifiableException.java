package com.twa.reservations.domain.exception;

import com.twa.reservations.domain.model.ReservationStatus;

/** The operation is not valid for the current state of the reservation. */
public class ReservationNotModifiableException extends DomainException {

    public ReservationNotModifiableException(String reservationReference, ReservationStatus status) {
        super("The operation is not valid for reservation %s because it is in status %s"
                .formatted(reservationReference, status));
    }
}
