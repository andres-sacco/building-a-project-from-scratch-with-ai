package com.twa.reservations.domain.exception;

/** The user data is not valid. */
public class InvalidUserException extends DomainException {

    public InvalidUserException(String message) {
        super(message);
    }
}
