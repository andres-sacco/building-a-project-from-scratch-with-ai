package com.twa.reservations.application.port.in;

import com.twa.reservations.application.query.ResultPage;
import com.twa.reservations.domain.model.Reservation;

/** Paginated listing of reservations, limited to what the requester can see. */
public interface ListReservationsUseCase {

    /**
     * @throws com.twa.reservations.domain.access.ReservationAccessDeniedException
     *         if an owner explicitly requests another user's listing
     */
    ResultPage<Reservation> list(ListReservationsQuery query);
}
