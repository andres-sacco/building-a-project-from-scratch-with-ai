package com.twa.reservations.application.service;

import com.twa.reservations.application.audit.AuditAction;
import com.twa.reservations.application.audit.AuditEntry;
import com.twa.reservations.application.exception.ConcurrentUpdateException;
import com.twa.reservations.application.exception.ReservationNotFoundException;
import com.twa.reservations.application.port.in.CancelReservationCommand;
import com.twa.reservations.application.port.in.CancelReservationUseCase;
import com.twa.reservations.application.port.out.AuditTrailPort;
import com.twa.reservations.application.port.out.EventOutboxPort;
import com.twa.reservations.application.port.out.ReservationRepositoryPort;
import com.twa.reservations.domain.access.ReservationAccessPolicy;
import com.twa.reservations.domain.event.ReservationCancelled;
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

/**
 * Cancellation of a reservation.
 *
 * <p>It was the cheapest operation to abuse: {@code DELETE} only asked for an
 * {@code If-Match}, and the {@code ETag} could be obtained from the anonymous
 * {@code GET}. Two requests cancelled anyone's reservation, and with the
 * integrated airlines that cancellation is irreversible.
 */
@Service
public class CancelReservationService implements CancelReservationUseCase {

    private static final Logger log = LoggerFactory.getLogger(CancelReservationService.class);

    private final ReservationRepositoryPort reservationRepository;
    private final EventOutboxPort eventOutbox;
    private final AuditTrailPort auditTrail;
    private final Clock clock;

    public CancelReservationService(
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
    public Reservation cancel(CancelReservationCommand command) {
        Objects.requireNonNull(command, "The command is required");
        ReservationId reservationId = ReservationId.of(command.reservationId());
        Instant now = clock.instant();

        Reservation current = reservationRepository
                .findById(reservationId)
                .orElseThrow(() -> new ReservationNotFoundException(reservationId));

        // Authorization before concurrency: a 409 on someone else's reservation
        // would already confirm that it exists and which version it has.
        if (!ReservationAccessPolicy.canWrite(command.actor(), current)) {
            auditTrail.record(AuditEntry.denied(
                    AuditAction.RESERVATION_ACCESS_DENIED, command.actor().email(), reservationId.toString(), now));
            throw new ReservationNotFoundException(reservationId);
        }

        if (current.version() != command.expectedVersion()) {
            throw new ConcurrentUpdateException(reservationId, command.expectedVersion(), current.version());
        }

        Reservation cancelled = current.cancel(now);
        Reservation saved = reservationRepository.save(cancelled);

        eventOutbox.enqueue(List.of(ReservationCancelled.of(saved)));
        auditTrail.record(AuditEntry.allowed(
                AuditAction.RESERVATION_CANCELLED,
                command.actor().email(),
                saved.requireId().toString(),
                saved.version(),
                now));

        // It was the line with the fewest fields of the four, and it is the one
        // behind the most frequent complaint ("I did not cancel"): without
        // `userId` there was no way to answer "show me everything this user did".
        log.atInfo()
                .addKeyValue("event", "reservation.cancelled")
                .addKeyValue("reservationId", saved.requireId().value())
                .addKeyValue("userId", saved.userId().value())
                .addKeyValue("reservationVersion", saved.version())
                .addKeyValue("itinerary.origin", saved.itinerary().origin().value())
                .addKeyValue(
                        "itinerary.destination", saved.itinerary().destination().value())
                .log("Reservation cancelled");
        return saved;
    }
}
