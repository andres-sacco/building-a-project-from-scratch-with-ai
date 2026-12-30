package com.twa.reservations.domain.exception;

/** The reservation is not valid (no passengers, duplicate passengers, etc.). */
public class InvalidReservationException extends DomainException {

    public InvalidReservationException(String message) {
        super(message);
    }
}
