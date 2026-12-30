package com.twa.reservations.application.port.in;

import com.twa.reservations.domain.access.Actor;
import java.util.Objects;

/**
 * Request to confirm a reservation.
 *
 * <p>The use case is not exposed over HTTP yet (see "Out of scope" in the
 * README), but it carries the requester anyway: authorization belongs to the
 * use case, so it has to be solved before the endpoint exists and not as part
 * of publishing it.
 *
 * @param reservationId   reservation to confirm
 * @param expectedVersion version the client worked on
 * @param actor           who requests the confirmation
 */
public record ConfirmReservationCommand(long reservationId, long expectedVersion, Actor actor) {

    public ConfirmReservationCommand {
        Objects.requireNonNull(actor, "The requester is required");
        if (expectedVersion < 0) {
            throw new IllegalArgumentException("expectedVersion cannot be negative");
        }
    }
}
