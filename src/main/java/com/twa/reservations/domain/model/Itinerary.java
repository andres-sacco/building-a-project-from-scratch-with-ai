package com.twa.reservations.domain.model;

import com.twa.reservations.domain.exception.InvalidItineraryException;
import java.time.Instant;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Ordered sequence of segments with their price.
 *
 * <p>The order matters and is part of the data model ({@code itinerary_segment.leg_order}):
 * EZE-SCL followed by SCL-MAD is an itinerary with a connection, and the other
 * way around is a different trip. Here the order is the position in the list.
 *
 * <p>The price lives in the itinerary and not in the segment because it is the
 * price of the whole trip: the same combination of legs can be sold at a
 * different price, and that is why the data model allows several itineraries
 * over the same segments.
 *
 * @param id empty while the itinerary is not persisted
 */
public record Itinerary(Optional<ItineraryId> id, Money price, List<Segment> segments) {

    public Itinerary {
        Objects.requireNonNull(id, "The id is required (use Optional.empty() if not assigned)");
        Objects.requireNonNull(price, "The price is required");
        Objects.requireNonNull(segments, "The segments are required");

        if (segments.isEmpty()) {
            throw new InvalidItineraryException("The itinerary must have at least one segment");
        }
        segments = List.copyOf(segments);
        validateNoDuplicates(segments);
        validateChaining(segments);
        validateChronology(segments);
    }

    /** New itinerary, without an id yet. */
    public static Itinerary newItinerary(Money price, List<Segment> segments) {
        return new Itinerary(Optional.empty(), price, segments);
    }

    /** Already persisted itinerary. */
    public static Itinerary existing(ItineraryId id, Money price, List<Segment> segments) {
        return new Itinerary(Optional.of(id), price, segments);
    }

    public Segment firstSegment() {
        return segments.getFirst();
    }

    public Segment lastSegment() {
        return segments.getLast();
    }

    public AirportCode origin() {
        return firstSegment().origin();
    }

    public AirportCode destination() {
        return lastSegment().destination();
    }

    public Instant firstDeparture() {
        return firstSegment().departureAt();
    }

    /** {@code true} if the trip has already started: the first leg departed. */
    public boolean hasDeparted(Instant reference) {
        return firstSegment().hasDeparted(reference);
    }

    /**
     * All the airports the itinerary touches, without repeats and in order of
     * appearance. This is what gets validated against the airport master data.
     */
    public Set<AirportCode> airports() {
        Set<AirportCode> airports = new LinkedHashSet<>();
        for (Segment segment : segments) {
            airports.add(segment.origin());
            airports.add(segment.destination());
        }
        return Collections.unmodifiableSet(airports);
    }

    public ItinerarySummary summary() {
        return new ItinerarySummary(origin(), destination(), firstDeparture(), segments.size(), price);
    }

    private static void validateNoDuplicates(List<Segment> segments) {
        Set<String> seen = new HashSet<>();
        for (Segment segment : segments) {
            if (!seen.add(segment.naturalKey())) {
                throw new InvalidItineraryException(
                        "Segment %s appears more than once in the itinerary".formatted(segment.naturalKey()));
            }
        }
    }

    /** The destination of each leg must be the origin of the next one. */
    private static void validateChaining(List<Segment> segments) {
        for (int i = 0; i < segments.size() - 1; i++) {
            Segment current = segments.get(i);
            Segment next = segments.get(i + 1);
            if (!current.destination().equals(next.origin())) {
                throw new InvalidItineraryException(
                        ("The segments do not chain: leg %d arrives at %s and the next one departs from %s")
                                .formatted(i + 1, current.destination(), next.origin()));
            }
        }
    }

    /** Each leg must depart after the previous one. */
    private static void validateChronology(List<Segment> segments) {
        for (int i = 0; i < segments.size() - 1; i++) {
            Instant current = segments.get(i).departureAt();
            Instant next = segments.get(i + 1).departureAt();
            if (!next.isAfter(current)) {
                throw new InvalidItineraryException(
                        ("The segments are not in chronological order: leg %d departs at %s "
                                        + "and the next one at %s")
                                .formatted(i + 1, current, next));
            }
        }
    }
}
