package com.twa.reservations.application.port.in;

import com.twa.reservations.domain.access.Actor;
import java.util.Objects;

/**
 * Request to replace the itinerary of a reservation.
 *
 * @param reservationId   reservation to modify
 * @param expectedVersion version the client worked on ({@code If-Match})
 * @param newItinerary    itinerary that replaces the current one
 * @param actor           who requests the modification
 */
public record ModifyReservationCommand(
        long reservationId, long expectedVersion, ItineraryData newItinerary, Actor actor) {

    public ModifyReservationCommand {
        Objects.requireNonNull(newItinerary, "newItinerary is required");
        Objects.requireNonNull(actor, "The requester is required");
        if (expectedVersion < 0) {
            throw new IllegalArgumentException("expectedVersion cannot be negative");
        }
    }
}
