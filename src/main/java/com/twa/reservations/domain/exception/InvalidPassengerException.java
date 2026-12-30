package com.twa.reservations.domain.exception;

/** The passenger data is not valid. */
public class InvalidPassengerException extends DomainException {

    public InvalidPassengerException(String message) {
        super(message);
    }
}
