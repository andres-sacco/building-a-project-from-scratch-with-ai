package com.twa.reservations.infrastructure.adapter.in.rest.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;

/**
 * Representation of a reservation.
 *
 * <p>Two things this DTO deliberately does <em>not</em> expose:
 *
 * <ul>
 *   <li><b>The version.</b> It is concurrency control, not a field of the
 *       reservation: it travels in the {@code ETag} header and comes back in
 *       {@code If-Match}. If it were in the body, the client would have two
 *       mechanisms for the same thing and the database version number would
 *       become part of the contract.</li>
 *   <li><b>The idempotency key.</b> It identifies a creation attempt, not the
 *       reservation; it is of no use to whoever reads it.</li>
 * </ul>
 *
 * <p>The identifiers are opaque strings: that they are integers in the
 * database is a detail the API does not leak, and that way they can be
 * migrated to another format without breaking clients.
 *
 * @param userId      owner of the reservation, identified by their email. It
 *                    is the same value sent when creating it and the one that
 *                    filters the listing
 * @param cancelledAt moment of the cancellation; {@code null} if the
 *                    reservation is not cancelled
 */
@Schema(name = "Reservation", description = """
                Representation of a reservation.

                It does not include the internal version number: concurrency is handled
                with `ETag` / `If-Match`. Nor the idempotency key, which identifies a
                creation attempt and is of no use to whoever reads the reservation.""")
public record ReservationResponse(
        @Schema(description = "Opaque identifier of the reservation.", example = "1042")
        String id,

        ReservationStatusDto status,

        @Schema(description = """
                Identifier of the user who owns the reservation: their email.

                It is the same value sent in `user.email` when creating the reservation,
                and the one passed as `userId` to filter the listing. The internal
                database identifier is not exposed: the email is what the client knows
                and what does not change meaning across environments.

                The first and last name of the user are not part of this resource.""", example = "ana.perez@example.com")
        String userId,

        ItineraryResponse itinerary,

        @Schema(description = "Passengers of the reservation, at least one.")
        List<PassengerResponse> passengers,

        @Schema(description = "Moment of creation, in UTC.", example = "2026-09-22T14:03:11Z")
        Instant createdAt,

        @Schema(description = "Moment of the last modification, in UTC.", example = "2026-09-22T14:03:11Z")
        Instant updatedAt,

        @Schema(
                description = "Moment of the cancellation, in UTC. Null if the reservation " + "is not cancelled.",
                example = "null",
                nullable = true)
        Instant cancelledAt) {}
