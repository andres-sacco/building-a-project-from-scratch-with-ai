package com.twa.reservations.infrastructure.adapter.in.rest.dto;

import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * Body for creating a reservation.
 *
 * <p>Two things that are not here, and why:
 *
 * <ul>
 *   <li><b>The buyer.</b> It comes from the token. Before, a {@code user}
 *       object traveled with their email, and with that anyone could create a
 *       reservation in a victim's name: the "your reservation" notification
 *       reached the victim, from our channel and with our reputation. The
 *       buyer's identity is not a field of the request, it is a
 *       credential.</li>
 *   <li><b>The idempotency key.</b> It travels in the
 *       {@code Idempotency-Key} header, because it describes the execution
 *       attempt and not the resource being created. Putting it in the body
 *       would force including it also in the output representations, where it
 *       means nothing to the client.</li>
 * </ul>
 */
@Schema(name = "CreateReservationRequest", description = """
                Data to create a reservation.

                **The buyer does not go in the body**: it comes from the token. The
                reservation is created in the name of the requester, and there is no way
                to book in someone else's name.

                Neither does the idempotency key: it travels in the `Idempotency-Key`
                header, because it describes the execution attempt and not the resource
                being created.""")
public record CreateReservationRequest(
        @NotNull(message = "The itinerary is required") @Valid
        ItineraryRequest itinerary,

        @ArraySchema(arraySchema = @Schema(description = "Passengers of the reservation."))
        @NotEmpty(message = "At least one passenger is required")
        // The minimum goes in @Size and not in @ArraySchema: the generator
        // derives minItems/maxItems from the validation constraints and
        // overrides whatever the documentation annotation declares. With
        // @NotEmpty alone, the document would announce minItems: 0 and lie.
        @Size(min = 1, max = 9, message = "Between 1 and 9 passengers are allowed per reservation")
        @Valid
        List<PassengerRequest> passengers) {}
