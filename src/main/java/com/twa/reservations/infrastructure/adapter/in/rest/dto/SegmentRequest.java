package com.twa.reservations.infrastructure.adapter.in.rest.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;

/**
 * Segment of an itinerary, as it arrives in the request body.
 *
 * <p>It has no position field: the order is that of the array. Having both
 * would open the door to them contradicting each other.
 */
@Schema(name = "SegmentRequest", description = "Segment of an itinerary to book.")
public record SegmentRequest(
        @Schema(description = "IATA code of the origin city. It is validated against the catalog.", example = "BUE")
        @NotBlank(message = "The origin is required")
        @Pattern(regexp = ApiFormats.AIRPORT_CODE, message = "Must be a 3-letter uppercase IATA code")
        String originAirportCode,

        @Schema(
                description = "IATA code of the destination city. It is validated against the catalog.",
                example = "SCL")
        @NotBlank(message = "The destination is required")
        @Pattern(regexp = ApiFormats.AIRPORT_CODE, message = "Must be a 3-letter uppercase IATA code")
        String destinationAirportCode,

        @Schema(description = "Airline operating the segment.", example = "AR")
        @NotBlank(message = "The airline is required")
        @Size(max = 50, message = "The airline cannot exceed 50 characters")
        String airline,

        @Schema(
                description = "Departure date and time, in UTC. It must be in the future.",
                example = "2027-03-15T22:40:00Z")
        @NotNull(message = "The departure date is required")
        Instant departureAt) {}
