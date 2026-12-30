package com.twa.reservations.application.service;

import com.twa.reservations.application.port.in.CreateReservationCommand;
import com.twa.reservations.application.port.in.CreateReservationResult;
import com.twa.reservations.application.port.in.CreateReservationUseCase;
import com.twa.reservations.domain.model.IdempotencyKey;
import com.twa.reservations.domain.model.Itinerary;
import com.twa.reservations.domain.model.Passenger;
import com.twa.reservations.domain.model.Reservation;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.stereotype.Service;

/**
 * Creation of a reservation, or retrieval of the one that already exists for
 * that idempotency key.
 *
 * <h2>Two changes of order that are about security, not style</h2>
 * <ol>
 *   <li><b>The buyer comes from the token.</b> There is no {@code UserData} in
 *       the command anymore: the user is built from the {@code actor}. With the
 *       email in the body, anyone could book in the name of
 *       {@code victim@example.com} and the "your reservation" notification
 *       reached the victim from our channel.</li>
 *   <li><b>The idempotency key is resolved within the user.</b> That forces us
 *       to look the user up before validating the request (not to register
 *       it: registration still happens at the end, when the request has
 *       passed every validation, so that an invalid request does not leave a
 *       row in the user master data).</li>
 * </ol>
 *
 * <h2>A change of order that is about availability</h2>
 * <b>This method is not transactional.</b> First the itinerary is built and
 * validated (which includes the HTTP call to the airport master data) and only
 * then is the transaction opened, in
 * {@link CreateReservationTransaction#apply}. With the call inside, a slow
 * catalog held a pool connection during all its retries, and a few concurrent
 * reservations exhausted the pool and brought down the whole API, including
 * the reads that do not touch the catalog. It is the same criterion that
 * already governs the rest of the integrations: degrade, do not propagate.
 */
@Service
public class CreateReservationService implements CreateReservationUseCase {

    private final ItineraryAssembler itineraryAssembler;
    private final AirportExistenceValidator airportValidator;
    private final ReservationIdempotencyLookup idempotencyLookup;
    private final CreateReservationTransaction transaction;
    private final Clock clock;

    CreateReservationService(
            ItineraryAssembler itineraryAssembler,
            AirportExistenceValidator airportValidator,
            ReservationIdempotencyLookup idempotencyLookup,
            CreateReservationTransaction transaction,
            Clock clock) {
        this.itineraryAssembler = Objects.requireNonNull(itineraryAssembler);
        this.airportValidator = Objects.requireNonNull(airportValidator);
        this.idempotencyLookup = Objects.requireNonNull(idempotencyLookup);
        this.transaction = Objects.requireNonNull(transaction);
        this.clock = Objects.requireNonNull(clock);
    }

    @Override
    public CreateReservationResult create(CreateReservationCommand command) {
        Objects.requireNonNull(command, "The command is required");
        Instant now = clock.instant();

        // The idempotency key FIRST. If this reservation already exists there is
        // nothing to validate, and the user's retry (which is the most likely
        // thing to happen with a degraded catalog) costs one index read instead
        // of another full round of queries against a provider that is already
        // struggling. The key protected the database; this also protects the
        // third party.
        Optional<Reservation> existing =
                idempotencyLookup.findExisting(command.actor().email(), IdempotencyKey.of(command.idempotencyKey()));
        if (existing.isPresent()) {
            return CreateReservationResult.alreadyExisted(existing.get());
        }

        // Outside the transaction, on purpose: the network is here.
        Itinerary itinerary = itineraryAssembler.toItinerary(command.itinerary());
        airportValidator.validate(itinerary);
        List<Passenger> passengers = itineraryAssembler.toPassengers(command.passengers());

        // The transaction checks the key again: seconds may have passed between
        // the read above and the write, and the race between two simultaneous
        // requests with the same key can only be resolved by the database's
        // UNIQUE.
        return transaction.apply(command, itinerary, passengers, now);
    }
}
