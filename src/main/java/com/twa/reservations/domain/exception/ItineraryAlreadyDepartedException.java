package com.twa.reservations.domain.exception;

/**
 * The operation is not valid because the itinerary has already started.
 *
 * <p>The departure of the first segment is used as the reference: once the
 * passenger has flown the first leg, the reservation cannot be created,
 * modified, or cancelled through this channel.
 */
public class ItineraryAlreadyDepartedException extends DomainException {

    public ItineraryAlreadyDepartedException(String message) {
        super(message);
    }
}
