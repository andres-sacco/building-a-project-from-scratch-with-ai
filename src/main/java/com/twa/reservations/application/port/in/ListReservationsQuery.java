package com.twa.reservations.application.port.in;

import com.twa.reservations.application.query.ReservationSearchCriteria;
import com.twa.reservations.domain.access.Actor;
import java.util.Objects;

/**
 * Listing request, with the criterion the client built and who requests it.
 *
 * <p>The criterion comes as it arrived: the use case <em>reduces</em> it to the
 * actor's scope before querying. They are kept apart on purpose, so that the
 * requested criterion and the effective criterion are two different things and
 * it can be tested that the reduction happens.
 */
public record ListReservationsQuery(ReservationSearchCriteria criteria, Actor actor) {

    public ListReservationsQuery {
        Objects.requireNonNull(criteria, "The search criterion is required");
        Objects.requireNonNull(actor, "The requester is required");
    }
}
