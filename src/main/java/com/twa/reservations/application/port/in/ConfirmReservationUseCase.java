package com.twa.reservations.application.port.in;

import com.twa.reservations.domain.model.Reservation;

/** Inbound port: confirm a pending reservation. */
public interface ConfirmReservationUseCase {

    /**
     * @throws com.twa.reservations.application.exception.ReservationNotFoundException  if it does not exist
     * @throws com.twa.reservations.application.exception.ConcurrentUpdateException     if another process modified it
     * @throws com.twa.reservations.domain.exception.ReservationNotModifiableException  if it is not pending
     */
    Reservation confirm(ConfirmReservationCommand command);
}
