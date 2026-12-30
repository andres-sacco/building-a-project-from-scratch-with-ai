package com.twa.reservations.domain.model;

/** Identifier of the itinerary ({@code BIGSERIAL} in the data model). */
public record ItineraryId(long value) {

    public ItineraryId {
        if (value <= 0) {
            throw new IllegalArgumentException("The itinerary id must be positive");
        }
    }

    public static ItineraryId of(long value) {
        return new ItineraryId(value);
    }

    @Override
    public String toString() {
        return Long.toString(value);
    }
}
