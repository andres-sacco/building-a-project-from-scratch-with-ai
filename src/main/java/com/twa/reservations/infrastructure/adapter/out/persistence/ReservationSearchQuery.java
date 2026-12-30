package com.twa.reservations.infrastructure.adapter.out.persistence;

import com.twa.reservations.application.port.out.ReservationRepositoryPort;
import com.twa.reservations.application.query.ReservationSearchCriteria;
import java.util.List;

/**
 * The two queries behind the reservation listing.
 *
 * <p>It is an internal interface of the persistence adapter, not a port: the
 * application does not know it and {@link ReservationRepositoryPort} did not
 * change its signature. It exists only so the count can be decorated with a
 * cache without {@link ReservationPersistenceAdapter} noticing, just as
 * {@code CachingAirportCatalog} decorates the airport master data.
 *
 * @see CachingReservationSearchQuery
 */
public interface ReservationSearchQuery {

    /** Total number of reservations that match the filter, ignoring pagination. */
    long count(ReservationSearchCriteria criteria);

    /** Ids of the requested page, already in the order of the criteria. */
    List<Long> findPageOfIds(ReservationSearchCriteria criteria);
}
