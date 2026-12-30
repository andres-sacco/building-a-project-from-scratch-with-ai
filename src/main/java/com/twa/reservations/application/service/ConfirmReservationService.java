package com.twa.reservations.application.service;

import com.twa.reservations.application.audit.AuditAction;
import com.twa.reservations.application.audit.AuditEntry;
import com.twa.reservations.application.exception.ConcurrentUpdateException;
import com.twa.reservations.application.exception.ReservationNotFoundException;
import com.twa.reservations.application.port.in.ConfirmReservationCommand;
import com.twa.reservations.application.port.in.ConfirmReservationUseCase;
import com.twa.reservations.application.port.out.AuditTrailPort;
import com.twa.reservations.application.port.out.EventOutboxPort;
import com.twa.reservations.application.port.out.ReservationRepositoryPort;
import com.twa.reservations.domain.access.ReservationAccessPolicy;
import com.twa.reservations.domain.event.ReservationConfirmed;
import com.twa.reservations.domain.model.Reservation;
import com.twa.reservations.domain.model.ReservationId;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Confirmation of a pending reservation. */
@Service
public class ConfirmReservationService implements ConfirmReservationUseCase {

    private static final Logger log = LoggerFactory.getLogger(ConfirmReservationService.class);

    private final ReservationRepositoryPort reservationRepository;
    private final EventOutboxPort eventOutbox;
    private final AuditTrailPort auditTrail;
    private final Clock clock;

    public ConfirmReservationService(
            ReservationRepositoryPort reservationRepository,
            EventOutboxPort eventOutbox,
            AuditTrailPort auditTrail,
            Clock clock) {
        this.reservationRepository = Objects.requireNonNull(reservationRepository);
        this.eventOutbox = Objects.requireNonNull(eventOutbox);
        this.auditTrail = Objects.requireNonNull(auditTrail);
        this.clock = Objects.requireNonNull(clock);
    }

    @Override
    @Transactional(timeout = 2)
    public Reservation confirm(ConfirmReservationCommand command) {
        Objects.requireNonNull(command, "The command is required");
        ReservationId reservationId = ReservationId.of(command.reservationId());
        Instant now = clock.instant();

        Reservation current = reservationRepository
                .findById(reservationId)
                .orElseThrow(() -> new ReservationNotFoundException(reservationId));

        if (!ReservationAccessPolicy.canWrite(command.actor(), current)) {
            auditTrail.record(AuditEntry.denied(
                    AuditAction.RESERVATION_ACCESS_DENIED, command.actor().email(), reservationId.toString(), now));
            throw new ReservationNotFoundException(reservationId);
        }

        if (current.version() != command.expectedVersion()) {
            throw new ConcurrentUpdateException(reservationId, command.expectedVersion(), current.version());
        }

        Reservation confirmed = current.confirm(now);
        Reservation saved = reservationRepository.save(confirmed);

        eventOutbox.enqueue(List.of(ReservationConfirmed.of(saved)));
        auditTrail.record(AuditEntry.allowed(
                AuditAction.RESERVATION_CONFIRMED,
                command.actor().email(),
                saved.requireId().toString(),
                saved.version(),
                now));

        // With `userId` and itinerary, which it did not carry before: the four
        // domain events share the same set of required fields.
        log.atInfo()
                .addKeyValue("event", "reservation.confirmed")
                .addKeyValue("reservationId", saved.requireId().value())
                .addKeyValue("userId", saved.userId().value())
                .addKeyValue("reservationVersion", saved.version())
                .addKeyValue("itinerary.origin", saved.itinerary().origin().value())
                .addKeyValue(
                        "itinerary.destination", saved.itinerary().destination().value())
                .log("Reservation confirmed");
        return saved;
    }
}
