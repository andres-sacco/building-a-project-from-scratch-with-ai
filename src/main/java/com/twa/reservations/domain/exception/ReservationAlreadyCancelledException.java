package com.twa.reservations.domain.exception;

/** An attempt was made to cancel a reservation that was already cancelled. */
public class ReservationAlreadyCancelledException extends DomainException {

    public ReservationAlreadyCancelledException(String reservationReference) {
        super("Reservation %s is already cancelled".formatted(reservationReference));
    }
}
