package com.twa.reservations.application.service;

import com.twa.reservations.application.port.out.ReservationRepositoryPort;
import com.twa.reservations.application.port.out.UserRepositoryPort;
import com.twa.reservations.domain.model.Email;
import com.twa.reservations.domain.model.IdempotencyKey;
import com.twa.reservations.domain.model.Reservation;
import java.util.Objects;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Resolves the idempotency key <strong>before</strong> validating the
 * itinerary.
 *
 * <p>The key already protected the database: two {@code POST}s with the same
 * {@code Idempotency-Key} create a single reservation. What it did not protect
 * was the <em>load</em>. A client that gives up after thirty seconds and
 * retries fired another full round of queries against a catalog that was
 * already degraded, while the previous request was still running. The key
 * prevented the double reservation (good) but not the amplification, which is
 * exactly what turns a third party's degradation into its outage.
 *
 * <p>With this query first, the user's retry costs one index read and returns
 * the reservation that already exists: there is nothing to validate on an
 * itinerary that was already saved.
 *
 * <p>It is a separate class and not a method of the use case because of the
 * architecture rule that already exists: {@code CreateReservationService}
 * cannot be transactional, because that would put the call to the catalog
 * inside the transaction and turn the provider's slowness into pool
 * exhaustion. Here the transaction is read-only, with its own ceiling and
 * without any dependency on the catalog.
 */
@Service
public class ReservationIdempotencyLookup {

    private final UserRepositoryPort userRepository;
    private final ReservationRepositoryPort reservationRepository;

    ReservationIdempotencyLookup(UserRepositoryPort userRepository, ReservationRepositoryPort reservationRepository) {
        this.userRepository = Objects.requireNonNull(userRepository);
        this.reservationRepository = Objects.requireNonNull(reservationRepository);
    }

    /**
     * @param timeout 1 second: they are two reads by unique index. More than
     *                that means the database is saturated, and then the right
     *                thing is to reject fast and not add to the queue.
     */
    @Transactional(readOnly = true, timeout = 1)
    public Optional<Reservation> findExisting(Email email, IdempotencyKey key) {
        if (email == null || key == null) {
            return Optional.empty();
        }
        return userRepository
                .findByEmail(email)
                .flatMap(user -> reservationRepository.findByIdempotencyKey(user.requireId(), key));
    }
}
