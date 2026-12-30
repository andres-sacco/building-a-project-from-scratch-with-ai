package com.twa.reservations.application.exception;

import com.twa.reservations.domain.model.ReservationId;

/** There is no reservation with the requested id. */
public class ReservationNotFoundException extends ApplicationException {

    private final ReservationId reservationId;

    public ReservationNotFoundException(ReservationId reservationId) {
        super("Reservation %s does not exist".formatted(reservationId));
        this.reservationId = reservationId;
    }

    public ReservationId reservationId() {
        return reservationId;
    }
}
