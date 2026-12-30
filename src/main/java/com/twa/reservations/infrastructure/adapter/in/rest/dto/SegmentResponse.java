package com.twa.reservations.infrastructure.adapter.in.rest.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;

/**
 * Segment of the itinerary.
 *
 * <p>Unlike the request, the response does carry {@code position}: the client
 * needs it to show "segment 1 of 2" without depending on its parser preserving
 * the order of the array.
 */
@Schema(name = "Segment", description = "Segment of the booked itinerary.")
public record SegmentResponse(
        @Schema(description = "Opaque identifier of the segment.", example = "310")
        String id,

        @Schema(description = "Position of the segment within the itinerary, 1-based.", example = "1")
        int position,

        @Schema(description = "IATA code of the origin city.", example = "BUE")
        String originAirportCode,

        @Schema(description = "IATA code of the destination city.", example = "SCL")
        String destinationAirportCode,

        @Schema(description = "Operating airline.", example = "AR")
        String airline,

        @Schema(description = "Departure date and time, in UTC.", example = "2027-03-15T22:40:00Z")
        Instant departureAt) {}
