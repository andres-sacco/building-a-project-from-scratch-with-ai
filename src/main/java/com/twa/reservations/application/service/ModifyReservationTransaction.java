package com.twa.reservations.application.service;

import com.twa.reservations.application.audit.AuditAction;
import com.twa.reservations.application.audit.AuditEntry;
import com.twa.reservations.application.exception.ConcurrentUpdateException;
import com.twa.reservations.application.exception.ReservationNotFoundException;
import com.twa.reservations.application.port.in.ModifyReservationCommand;
import com.twa.reservations.application.port.out.AuditTrailPort;
import com.twa.reservations.application.port.out.EventOutboxPort;
import com.twa.reservations.application.port.out.ReservationRepositoryPort;
import com.twa.reservations.domain.event.ReservationModified;
import com.twa.reservations.domain.model.Itinerary;
import com.twa.reservations.domain.model.Reservation;
import com.twa.reservations.domain.model.ReservationId;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The transactional part of the modification: database only.
 *
 * <p>It reads the reservation again and checks the version again inside the
 * transaction. It is not a pointless repetition of what the use case already
 * did: between the read of the preconditions and this transaction there is an
 * HTTP call to the airport master data, and in that window another request
 * may have modified the reservation. The check here is the one that counts,
 * and the one in the use case exists to exit early and not waste the call to
 * the catalog.
 *
 * <p>The reason for having the call outside is in
 * {@link CreateReservationTransaction}: inside, a slow catalog holds a pool
 * connection during all its retries.
 */
@Service
class ModifyReservationTransaction {

    private static final Logger log = LoggerFactory.getLogger(ModifyReservationTransaction.class);

    private final ReservationRepositoryPort reservationRepository;
    private final EventOutboxPort eventOutbox;
    private final AuditTrailPort auditTrail;

    ModifyReservationTransaction(
            ReservationRepositoryPort reservationRepository, EventOutboxPort eventOutbox, AuditTrailPort auditTrail) {
        this.reservationRepository = Objects.requireNonNull(reservationRepository);
        this.eventOutbox = Objects.requireNonNull(eventOutbox);
        this.auditTrail = Objects.requireNonNull(auditTrail);
    }

    // timeout = 1: see CreateReservationTransaction. The ceiling for the whole
    // set, which the per-statement statement_timeout does not cover, and the
    // persistence line of the request budget.
    @Transactional(timeout = 1)
    Reservation apply(ModifyReservationCommand command, Itinerary newItinerary, Instant now) {
        ReservationId reservationId = ReservationId.of(command.reservationId());

        Reservation current = reservationRepository
                .findById(reservationId)
                .orElseThrow(() -> new ReservationNotFoundException(reservationId));

        if (current.version() != command.expectedVersion()) {
            throw new ConcurrentUpdateException(reservationId, command.expectedVersion(), current.version());
        }

        Itinerary previousItinerary = current.itinerary();
        Reservation modified = current.changeItinerary(newItinerary, now);
        Reservation saved = reservationRepository.save(modified);

        eventOutbox.enqueue(List.of(ReservationModified.of(saved, previousItinerary)));
        auditTrail.record(AuditEntry.allowed(
                AuditAction.RESERVATION_MODIFIED,
                command.actor().email(),
                saved.requireId().toString(),
                saved.version(),
                now));

        log.atInfo()
                .addKeyValue("event", "reservation.modified")
                .addKeyValue("reservationId", saved.requireId().value())
                .addKeyValue("userId", saved.userId().value())
                .addKeyValue("reservationVersion", saved.version())
                .addKeyValue("itinerary.origin", saved.itinerary().origin().value())
                .addKeyValue(
                        "itinerary.destination", saved.itinerary().destination().value())
                .addKeyValue(
                        "itinerary.previousOrigin", previousItinerary.origin().value())
                .addKeyValue(
                        "itinerary.previousDestination",
                        previousItinerary.destination().value())
                .log("Reservation modified");
        return saved;
    }
}
