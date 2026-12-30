package com.twa.reservations.application.service;

import com.twa.reservations.application.audit.AuditAction;
import com.twa.reservations.application.audit.AuditEntry;
import com.twa.reservations.application.exception.ReservationNotFoundException;
import com.twa.reservations.application.port.in.GetReservationQuery;
import com.twa.reservations.application.port.in.GetReservationUseCase;
import com.twa.reservations.application.port.out.AuditTrailPort;
import com.twa.reservations.application.port.out.ReservationRepositoryPort;
import com.twa.reservations.domain.access.ReservationAccessPolicy;
import com.twa.reservations.domain.model.Reservation;
import com.twa.reservations.domain.model.ReservationId;
import java.time.Clock;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Read of a reservation by id.
 *
 * <p>It is the use case that closed the enumeration: the id is a
 * {@code BIGSERIAL} exposed as is, so without per-resource authorization a
 * {@code for} over the ids dumped the document and date of birth of every
 * passenger in the system.
 */
@Service
public class GetReservationService implements GetReservationUseCase {

    private final ReservationRepositoryPort reservationRepository;
    private final AuditTrailPort auditTrail;
    private final Clock clock;

    public GetReservationService(
            ReservationRepositoryPort reservationRepository, AuditTrailPort auditTrail, Clock clock) {
        this.reservationRepository = Objects.requireNonNull(reservationRepository);
        this.auditTrail = Objects.requireNonNull(auditTrail);
        this.clock = Objects.requireNonNull(clock);
    }

    /**
     * It is no longer {@code readOnly}: the rejection writes an audit row, and
     * it has to be written in the same transaction that detects it so that the
     * evidence of the attempt cannot be lost while the response does go out.
     */
    @Override
    @Transactional(timeout = 2)
    public Reservation get(GetReservationQuery query) {
        Objects.requireNonNull(query, "The request is required");
        ReservationId reservationId = query.reservationId();

        Reservation reservation = reservationRepository
                .findById(reservationId)
                .orElseThrow(() -> new ReservationNotFoundException(reservationId));

        if (!ReservationAccessPolicy.canRead(query.actor(), reservation)) {
            // The attempt is audited and the response is the same as if it did
            // not exist. Whoever asked learns nothing; we do: a burst of these
            // rows is an enumeration in progress.
            auditTrail.record(AuditEntry.denied(
                    AuditAction.RESERVATION_ACCESS_DENIED,
                    query.actor().email(),
                    reservationId.toString(),
                    clock.instant()));
            throw new ReservationNotFoundException(reservationId);
        }
        return reservation;
    }
}
