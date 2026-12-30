package com.twa.reservations.application.port.in;

import com.twa.reservations.domain.model.Reservation;

/** Inbound port: cancel a reservation. */
public interface CancelReservationUseCase {

    /**
     * @throws com.twa.reservations.application.exception.ReservationNotFoundException    if it does not exist
     * @throws com.twa.reservations.application.exception.ConcurrentUpdateException       if another process modified it
     * @throws com.twa.reservations.domain.exception.ReservationAlreadyCancelledException if it was already cancelled
     */
    Reservation cancel(CancelReservationCommand command);
}
