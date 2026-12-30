package com.twa.reservations.application.port.in;

/** Inbound port: create a reservation. */
public interface CreateReservationUseCase {

    /**
     * Creates the reservation, or returns the existing one if the idempotency
     * key was used before. In that case it does not notify again.
     *
     * <p>The result says which of the two cases happened: the inbound adapter
     * needs it to tell a creation from a retry, and here it is known without
     * querying again.
     *
     * @throws com.twa.reservations.application.exception.UnknownAirportException   if an airport does not exist
     * @throws com.twa.reservations.application.exception.UnknownUserException      if the user does not exist
     * @throws com.twa.reservations.application.exception.DuplicateReservationException
     *         if another request with the same key won the race; the adapter must retry once
     * @throws com.twa.reservations.domain.exception.DomainException                if the data violate a business rule
     */
    CreateReservationResult create(CreateReservationCommand command);
}
