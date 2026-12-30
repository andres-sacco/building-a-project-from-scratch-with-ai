package com.twa.reservations.application.service;

import com.twa.reservations.application.port.in.ListReservationsQuery;
import com.twa.reservations.application.port.in.ListReservationsUseCase;
import com.twa.reservations.application.port.out.ReservationRepositoryPort;
import com.twa.reservations.application.query.ReservationSearchCriteria;
import com.twa.reservations.application.query.ResultPage;
import com.twa.reservations.domain.access.ReservationAccessPolicy;
import com.twa.reservations.domain.model.Email;
import com.twa.reservations.domain.model.Reservation;
import java.util.Objects;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Paginated listing of reservations.
 *
 * <p>The fundamental change is in one line: the user filter is no longer what
 * the client sent but what the policy lets it see. Before, a
 * {@code GET /v1/reservations} without parameters returned everyone's
 * reservations 100 per page, which is the whole database (with the passengers'
 * documents) in a few minutes of scraping.
 */
@Service
public class ListReservationsService implements ListReservationsUseCase {

    private final ReservationRepositoryPort reservationRepository;

    public ListReservationsService(ReservationRepositoryPort reservationRepository) {
        this.reservationRepository = Objects.requireNonNull(reservationRepository);
    }

    @Override
    @Transactional(readOnly = true, timeout = 2)
    public ResultPage<Reservation> list(ListReservationsQuery query) {
        Objects.requireNonNull(query, "The request is required");

        ReservationSearchCriteria requested = query.criteria();
        Optional<Email> owner = ReservationAccessPolicy.ownerFilterFor(query.actor(), requested.userEmail());

        return reservationRepository.search(requested.restrictedTo(owner));
    }
}
