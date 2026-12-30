package com.twa.reservations.application.service;

import com.twa.reservations.application.audit.AuditAction;
import com.twa.reservations.application.audit.AuditEntry;
import com.twa.reservations.application.exception.ConcurrentUpdateException;
import com.twa.reservations.application.exception.ReservationNotFoundException;
import com.twa.reservations.application.port.in.ModifyReservationCommand;
import com.twa.reservations.application.port.in.ModifyReservationUseCase;
import com.twa.reservations.application.port.out.AuditTrailPort;
import com.twa.reservations.application.port.out.ReservationRepositoryPort;
import com.twa.reservations.domain.access.ReservationAccessPolicy;
import com.twa.reservations.domain.model.Itinerary;
import com.twa.reservations.domain.model.Reservation;
import com.twa.reservations.domain.model.ReservationId;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import org.springframework.stereotype.Service;

/**
 * Replacement of the itinerary of an active reservation.
 *
 * <p><b>It is not transactional.</b> The preconditions are checked first, the
 * call to the airport master data happens next and the transaction is opened
 * at the end, in {@link ModifyReservationTransaction#apply}: that way a
 * degradation of the catalog does not hold pool connections and does not turn
 * into an outage of the whole API. The version check is repeated inside the
 * transaction, which is where it counts.
 */
@Service
public class ModifyReservationService implements ModifyReservationUseCase {

    private final ReservationRepositoryPort reservationRepository;
    private final ItineraryAssembler itineraryAssembler;
    private final AirportExistenceValidator airportValidator;
    private final ModifyReservationTransaction transaction;
    private final AuditTrailPort auditTrail;
    private final Clock clock;

    ModifyReservationService(
            ReservationRepositoryPort reservationRepository,
            ItineraryAssembler itineraryAssembler,
            AirportExistenceValidator airportValidator,
            ModifyReservationTransaction transaction,
            AuditTrailPort auditTrail,
            Clock clock) {
        this.reservationRepository = Objects.requireNonNull(reservationRepository);
        this.itineraryAssembler = Objects.requireNonNull(itineraryAssembler);
        this.airportValidator = Objects.requireNonNull(airportValidator);
        this.transaction = Objects.requireNonNull(transaction);
        this.auditTrail = Objects.requireNonNull(auditTrail);
        this.clock = Objects.requireNonNull(clock);
    }

    @Override
    public Reservation modify(ModifyReservationCommand command) {
        Objects.requireNonNull(command, "The command is required");
        ReservationId reservationId = ReservationId.of(command.reservationId());
        Instant now = clock.instant();

        Reservation current = reservationRepository
                .findById(reservationId)
                .orElseThrow(() -> new ReservationNotFoundException(reservationId));

        // Who first, everything else after: without this, a request on someone
        // else's reservation got as far as querying the airport catalog and
        // returning a 409 with the real version of the resource.
        //
        // The record of the rejection is written in its own transaction (the
        // audit adapter takes care of it), so it does not depend on there
        // being one open here.
        if (!ReservationAccessPolicy.canWrite(command.actor(), current)) {
            auditTrail.record(AuditEntry.denied(
                    AuditAction.RESERVATION_ACCESS_DENIED, command.actor().email(), reservationId.toString(), now));
            throw new ReservationNotFoundException(reservationId);
        }

        // Early exit: if the client worked on an old version, it is rejected
        // before validating airports and before trying to write.
        if (current.version() != command.expectedVersion()) {
            throw new ConcurrentUpdateException(reservationId, command.expectedVersion(), current.version());
        }

        // The network, outside the transaction.
        Itinerary newItinerary = itineraryAssembler.toItinerary(command.newItinerary());
        airportValidator.validate(newItinerary);

        return transaction.apply(command, newItinerary, now);
    }
}
