package com.twa.reservations.application.port.in;

import com.twa.reservations.domain.model.Reservation;
import java.util.Objects;

/**
 * Result of creating a reservation: the reservation and whether this
 * invocation was the one that created it.
 *
 * <p>The use case is idempotent, so returning only the reservation leaves
 * ambiguous what the inbound adapter needs to know: with the same idempotency
 * key, the first call creates the reservation and the following ones return
 * the same one. Whoever translates that to HTTP has to tell a
 * {@code 201 Created} from a retry {@code 200 OK}, and the only one that can
 * answer that without querying again is the use case itself.
 *
 * @param reservation the reservation, always persisted and with an assigned id
 * @param created     {@code true} if this invocation created it;
 *                    {@code false} if it already existed for that key
 */
public record CreateReservationResult(Reservation reservation, boolean created) {

    public CreateReservationResult {
        Objects.requireNonNull(reservation, "The reservation is required");
    }

    /** Actual creation: the reservation did not exist. */
    public static CreateReservationResult created(Reservation reservation) {
        return new CreateReservationResult(reservation, true);
    }

    /** Retry: there was already a reservation for that idempotency key. */
    public static CreateReservationResult alreadyExisted(Reservation reservation) {
        return new CreateReservationResult(reservation, false);
    }
}
