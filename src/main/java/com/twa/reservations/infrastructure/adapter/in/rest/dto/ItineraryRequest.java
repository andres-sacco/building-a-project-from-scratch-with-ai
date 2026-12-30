package com.twa.reservations.infrastructure.adapter.in.rest.dto;

import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * Itinerary to book.
 *
 * <p>The price travels as a decimal string and not as a JSON number:
 * JavaScript clients parse numbers as {@code double} and {@code 1350.10} stops
 * being exactly that. Format validation happens here; business validation
 * (range, scale) is done by {@code Money} in the domain.
 */
@Schema(name = "ItineraryRequest", description = """
                Itinerary to book.

                The order of the `segments` array **is** the flight order: no position
                field is sent, so that there are not two sources of truth that could
                contradict each other.

                Rules validated with 400: each segment must have an origin different from
                its destination, departures must be increasing, the destination of a
                segment must be the origin of the next one, and all codes must exist in
                the airport catalog.""")
public record ItineraryRequest(
        @Schema(description = "Total price of the itinerary, as an exact decimal string.", example = "1350.00")
        @NotBlank(message = "The price is required")
        @Pattern(
                regexp = ApiFormats.DECIMAL_AMOUNT,
                message = "Must be an amount with up to 8 integer digits and 2 decimals")
        String price,

        @Schema(description = "ISO 4217 currency code.", example = "USD")
        @NotBlank(message = "The currency is required")
        @Pattern(regexp = ApiFormats.CURRENCY_CODE, message = "Must be a 3-letter uppercase ISO 4217 code")
        String currency,

        @ArraySchema(
                arraySchema = @Schema(description = "Segments in flight order. The first one departs from the origin."))
        @NotEmpty(message = "The itinerary must have at least one segment")
        // See the note in CreateReservationRequest: the minimum has to be in
        // @Size so that it reaches the document as minItems: 1.
        @Size(min = 1, max = 10, message = "The itinerary must have between 1 and 10 segments")
        @Valid
        List<SegmentRequest> segments) {}
