package com.twa.reservations.application.port.in;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;

/**
 * Itinerary data as the use case receives it: price, currency and the segments
 * in order.
 *
 * <p>The order of the list is the order of the trip; it is carried as is to
 * the {@code itinerary_segment.leg_order} column.
 */
public record ItineraryData(BigDecimal price, String currency, List<SegmentData> segments) {

    public ItineraryData {
        Objects.requireNonNull(segments, "segments is required");
        segments = List.copyOf(segments);
    }
}
