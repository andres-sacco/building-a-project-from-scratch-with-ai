package com.twa.reservations.application.port.in;

import com.twa.reservations.domain.model.Reservation;

/** Read of a reservation by its identifier. */
public interface GetReservationUseCase {

    /**
     * Returns the reservation if the requester can see it.
     *
     * @throws com.twa.reservations.application.exception.ReservationNotFoundException
     *         if it does not exist <b>or</b> if it does not belong to the requester.
     *         It is the same error on purpose: telling them apart would turn the
     *         pair of codes into a census of the reservations in the system.
     */
    Reservation get(GetReservationQuery query);
}
