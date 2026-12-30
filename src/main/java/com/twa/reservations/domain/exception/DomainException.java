package com.twa.reservations.domain.exception;

/**
 * Root of the business errors. The domain knows nothing about HTTP or any other
 * technology: the inbound adapter is the one that translates these exceptions
 * into the corresponding protocol (for example, a 4xx in REST).
 */
public abstract class DomainException extends RuntimeException {

    protected DomainException(String message) {
        super(message);
    }
}
