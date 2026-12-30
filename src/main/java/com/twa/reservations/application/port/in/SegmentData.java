package com.twa.reservations.application.port.in;

import java.time.Instant;
import java.util.Objects;

/**
 * Segment data as the use case receives it.
 *
 * <p>Primitive types on purpose: it is the contract with the inbound adapters,
 * which must not build domain value objects. The translation, with its
 * validations, happens in a single place.
 */
public record SegmentData(
        String originAirportCode, String destinationAirportCode, String airline, Instant departureAt) {

    public SegmentData {
        Objects.requireNonNull(departureAt, "departureAt is required");
    }
}
