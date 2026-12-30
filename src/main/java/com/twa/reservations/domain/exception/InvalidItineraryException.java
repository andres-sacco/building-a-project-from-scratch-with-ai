package com.twa.reservations.domain.exception;

/** The itinerary is inconsistent (same origin and destination, reversed dates, etc.). */
public class InvalidItineraryException extends DomainException {

    public InvalidItineraryException(String message) {
        super(message);
    }
}
