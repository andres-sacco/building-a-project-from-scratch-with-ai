package com.twa.reservations.domain.exception;

/** The amount or the currency is not valid. */
public class InvalidMoneyException extends DomainException {

    public InvalidMoneyException(String message) {
        super(message);
    }
}
