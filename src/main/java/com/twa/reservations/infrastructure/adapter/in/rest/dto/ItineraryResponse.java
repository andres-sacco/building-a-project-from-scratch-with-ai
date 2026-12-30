package com.twa.reservations.infrastructure.adapter.in.rest.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;

/**
 * Booked itinerary.
 *
 * <p>{@code origin}, {@code destination} and {@code firstDepartureAt} are
 * derived from the segments. They are exposed anyway because they are what
 * every listing shows, and computing them would force every client to walk the
 * array and to know the rule that the first segment rules.
 */
@Schema(name = "Itinerary", description = "Booked itinerary, with its segments in flight order.")
public record ItineraryResponse(
        @Schema(description = "Opaque identifier of the itinerary.", example = "204")
        String id,

        MoneyResponse price,

        @Schema(description = "Origin of the trip: that of the first segment.", example = "BUE")
        String origin,

        @Schema(description = "Destination of the trip: that of the last segment.", example = "MIA")
        String destination,

        @Schema(description = "Departure of the first segment, in UTC.", example = "2027-03-15T22:40:00Z")
        Instant firstDepartureAt,

        @Schema(description = "Segments in flight order.") List<SegmentResponse> segments) {}
