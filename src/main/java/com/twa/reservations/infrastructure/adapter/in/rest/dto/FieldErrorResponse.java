package com.twa.reservations.infrastructure.adapter.in.rest.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * A field rejected by validation.
 *
 * <p>It goes inside the {@code errors} of the error body, and it is what lets
 * a form flag the exact field instead of showing a generic banner.
 *
 * @param field   path of the field inside the request body
 * @param code    machine-readable reason for the rejection
 * @param message human-readable explanation
 */
@Schema(name = "FieldError", description = "A field rejected by the request validation.")
public record FieldErrorResponse(
        @Schema(
                description = "Path of the invalid field inside the request body, " + "in dot and bracket notation.",
                example = "itinerary.segments[0].originAirportCode")
        String field,

        @Schema(description = "Machine-readable reason for the rejection.", example = "PATTERN")
        String code,

        @Schema(description = "Human-readable explanation.", example = "Must be a 3-letter uppercase IATA code")
        String message) {}
