package com.twa.reservations.infrastructure.adapter.in.rest.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

/**
 * Body for updating a reservation.
 *
 * <p>Only the itinerary: the user and the passengers are part of the
 * commercial identity of the reservation, and changing them means cancelling
 * and booking again. The use case behind it ({@code ModifyReservationUseCase})
 * does not accept anything else either.
 */
@Schema(name = "UpdateReservationRequest", description = """
                Data to update a reservation.

                Only the itinerary can be modified: the owner user and the passengers are
                part of the commercial identity of the reservation, and changing them
                requires cancelling and booking again.""")
public record UpdateReservationRequest(
        @NotNull(message = "The itinerary is required") @Valid
        ItineraryRequest itinerary) {}
