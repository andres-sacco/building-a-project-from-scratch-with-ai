package com.twa.reservations.domain.exception;

/** The airport code does not follow the IATA format (3 letters). */
public class InvalidAirportCodeException extends DomainException {

    public InvalidAirportCodeException(String message) {
        super(message);
    }
}
