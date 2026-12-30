package com.twa.reservations.application.port.in;

import com.twa.reservations.domain.access.Actor;
import com.twa.reservations.domain.model.ReservationId;
import java.util.Objects;

/**
 * Request to read a reservation by id.
 *
 * <p>The read also carries a requester, and it is the case that matters most:
 * the {@code GET} by id was the cheapest way to drain the passenger data of
 * the whole system by walking through the ids.
 *
 * @param reservationId reservation to read
 * @param actor         who requests it
 */
public record GetReservationQuery(ReservationId reservationId, Actor actor) {

    public GetReservationQuery {
        Objects.requireNonNull(reservationId, "The id is required");
        Objects.requireNonNull(actor, "The requester is required");
    }
}
