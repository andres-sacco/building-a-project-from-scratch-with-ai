package com.twa.reservations.domain.exception;

/** The segment is not valid (origin equal to destination, missing airline, etc.). */
public class InvalidSegmentException extends DomainException {

    public InvalidSegmentException(String message) {
        super(message);
    }
}
