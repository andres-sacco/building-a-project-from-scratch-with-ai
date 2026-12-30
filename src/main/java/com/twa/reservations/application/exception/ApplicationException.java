package com.twa.reservations.application.exception;

/**
 * Root of the application-layer errors: cases that are not rules of the
 * aggregate but orchestration problems (the reservation does not exist, an
 * airport is not in the master data, another process wrote first).
 */
public abstract class ApplicationException extends RuntimeException {

    protected ApplicationException(String message) {
        super(message);
    }

    protected ApplicationException(String message, Throwable cause) {
        super(message, cause);
    }
}
