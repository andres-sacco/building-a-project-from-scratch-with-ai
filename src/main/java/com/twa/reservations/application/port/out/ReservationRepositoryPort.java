package com.twa.reservations.application.port.out;

import com.twa.reservations.application.exception.ConcurrentUpdateException;
import com.twa.reservations.application.exception.DuplicateReservationException;
import com.twa.reservations.application.exception.UnknownUserException;
import com.twa.reservations.application.query.ReservationSearchCriteria;
import com.twa.reservations.application.query.ResultPage;
import com.twa.reservations.domain.model.IdempotencyKey;
import com.twa.reservations.domain.model.Reservation;
import com.twa.reservations.domain.model.ReservationId;
import com.twa.reservations.domain.model.UserId;
import java.util.Optional;

/** Persistence of the {@code Reservation} aggregate. */
public interface ReservationRepositoryPort {

    Optional<Reservation> findById(ReservationId reservationId);

    /**
     * Finds the reservation created by <b>that user</b> with that idempotency
     * key.
     *
     * <p>The key alone is not enough as a criterion. It is a UUID that travels
     * in a header, and a header ends up in the access logs of every proxy along
     * the way, in the traces of the mobile SDKs and in the history of the
     * support tools. With a lookup by key alone, anyone who got hold of a used
     * key obtained its owner's full reservation (with the passengers'
     * documents) by resending it in a creation. Scoping the key to the user, a
     * leaked key is useless from another identity: for the attacker it is a
     * new key, and the creation it triggers is their own.
     *
     * @throws DuplicateReservationException never from here; see {@link #save(Reservation)}
     */
    Optional<Reservation> findByIdempotencyKey(UserId owner, IdempotencyKey idempotencyKey);

    ResultPage<Reservation> search(ReservationSearchCriteria criteria);

    /**
     * @throws DuplicateReservationException if the (user, idempotency key) pair already exists
     * @throws UnknownUserException          if the user of the reservation is not registered
     * @throws ConcurrentUpdateException     if the stored version changed
     */
    Reservation save(Reservation reservation);
}
