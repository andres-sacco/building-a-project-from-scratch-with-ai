package com.twa.reservations.application.port.in;

import com.twa.reservations.domain.access.Actor;
import java.util.Objects;

/**
 * Request to cancel a reservation.
 *
 * <p>The {@code actor} is not audit data: it is part of the command because
 * without it the use case cannot decide whether the cancellation is allowed.
 * It is the difference between authorizing in the controller, where it only
 * protects that adapter, and authorizing in the use case, where it protects the
 * operation whatever door it comes in through.
 *
 * @param reservationId   reservation to cancel
 * @param expectedVersion version the client worked on ({@code If-Match})
 * @param actor           who requests the cancellation
 */
public record CancelReservationCommand(long reservationId, long expectedVersion, Actor actor) {

    public CancelReservationCommand {
        Objects.requireNonNull(actor, "The requester is required");
        if (expectedVersion < 0) {
            throw new IllegalArgumentException("expectedVersion cannot be negative");
        }
    }
}
