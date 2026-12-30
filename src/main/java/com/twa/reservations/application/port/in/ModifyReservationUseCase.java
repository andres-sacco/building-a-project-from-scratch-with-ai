package com.twa.reservations.application.port.in;

import com.twa.reservations.domain.model.Reservation;

/** Inbound port: change the itinerary of a reservation. */
public interface ModifyReservationUseCase {

    /**
     * @throws com.twa.reservations.application.exception.ReservationNotFoundException if it does not exist
     * @throws com.twa.reservations.application.exception.ConcurrentUpdateException    if another process modified it
     * @throws com.twa.reservations.application.exception.UnknownAirportException      if an airport does not exist
     */
    Reservation modify(ModifyReservationCommand command);
}
