package com.twa.reservations.domain.model;

import java.time.Instant;
import java.util.Objects;

/**
 * Summary of the itinerary carried in domain events.
 *
 * <p>Events do not carry the full itinerary: the notification consumer needs
 * to know what was booked, not the whole list of legs. Sending less also
 * avoids breaking consumers every time the internal details of the itinerary
 * change.
 */
public record ItinerarySummary(
        AirportCode origin, AirportCode destination, Instant firstDeparture, int segmentCount, Money price) {

    public ItinerarySummary {
        Objects.requireNonNull(origin, "The origin is required");
        Objects.requireNonNull(destination, "The destination is required");
        Objects.requireNonNull(firstDeparture, "The departure date is required");
        Objects.requireNonNull(price, "The price is required");
        if (segmentCount < 1) {
            throw new IllegalArgumentException("The itinerary must have at least one segment");
        }
    }

    /** {@code true} if the itinerary has connections. */
    public boolean hasConnections() {
        return segmentCount > 1;
    }
}
