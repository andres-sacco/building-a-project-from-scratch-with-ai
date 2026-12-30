package com.twa.reservations.domain.model;

import com.twa.reservations.domain.exception.InvalidSegmentException;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * Flight leg: origin, destination, airline, and departure date.
 *
 * <p>It is shared across itineraries: tomorrow's EZE-SCL flight is the same
 * fact for every reservation that includes it. That is why the data model
 * declares it {@code UNIQUE (origin, destination, airline, flight_date)} (that is
 * its natural key, expressed here as {@link #naturalKey()}) and the
 * persistence adapter reuses the existing row instead of duplicating it.
 *
 * <p>There is only a departure date: the data model does not record the
 * arrival, so the domain does not make it up either.
 *
 * @param id empty while the segment is not persisted
 */
public record Segment(
        Optional<SegmentId> id, AirportCode origin, AirportCode destination, String airline, Instant departureAt) {

    private static final int MAX_AIRLINE_LENGTH = 50;

    public Segment {
        Objects.requireNonNull(id, "The id is required (use Optional.empty() if not assigned)");
        Objects.requireNonNull(origin, "The origin is required");
        Objects.requireNonNull(destination, "The destination is required");
        Objects.requireNonNull(departureAt, "The flight date is required");

        if (airline == null || airline.isBlank()) {
            throw new InvalidSegmentException("The airline is required");
        }
        airline = airline.trim().toUpperCase(Locale.ROOT);
        if (airline.length() > MAX_AIRLINE_LENGTH) {
            throw new InvalidSegmentException("The airline cannot exceed %d characters".formatted(MAX_AIRLINE_LENGTH));
        }
        if (origin.equals(destination)) {
            throw new InvalidSegmentException(
                    "The origin and the destination cannot be the same airport (%s)".formatted(origin));
        }
    }

    /** New segment, without an id yet. */
    public static Segment newSegment(AirportCode origin, AirportCode destination, String airline, Instant departureAt) {
        return new Segment(Optional.empty(), origin, destination, airline, departureAt);
    }

    /** Already persisted segment. */
    public static Segment existing(
            SegmentId id, AirportCode origin, AirportCode destination, String airline, Instant departureAt) {
        return new Segment(Optional.of(id), origin, destination, airline, departureAt);
    }

    /**
     * Natural key of the segment, the same as the {@code UNIQUE} in the data
     * model. Two segments with the same key are the same flight, whether or
     * not they have the same id assigned.
     */
    public String naturalKey() {
        return "%s|%s|%s|%s".formatted(origin, destination, airline, departureAt);
    }

    /** {@code true} if the leg has already departed relative to the given instant. */
    public boolean hasDeparted(Instant reference) {
        Objects.requireNonNull(reference, "The reference instant is required");
        return !departureAt.isAfter(reference);
    }
}
