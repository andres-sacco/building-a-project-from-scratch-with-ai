package com.twa.reservations.application.port.out;

import com.twa.reservations.domain.model.AirportCode;
import java.util.Collection;
import java.util.Set;

/**
 * Airport master data: the source of truth for which codes exist.
 *
 * <p>The port asks about the <strong>whole set</strong> of the itinerary and
 * not one code at a time, and that is not a convenience detail. While the
 * question was {@code boolean exists(AirportCode)}, the adapter could do
 * nothing better than a serial loop: the worst case of an itinerary was the
 * <em>sum</em> of the worst case of each city, and there was no place to put a
 * time ceiling for the whole request. With the question in bulk, the adapter
 * can group the cache read, resolve what is missing in parallel and cut off by
 * budget, without the use case learning anything about it.
 *
 * <p>It returns the codes that <strong>do not exist</strong>, not the ones
 * that do: it is the answer the validator needs and it saves the caller from
 * computing a set difference to find out.
 *
 * <p>If the master data cannot be queried and there is nothing to answer
 * with, the adapter throws {@code AirportCatalogUnavailableException}. It
 * never returns a code as nonexistent because it could not find out: that
 * would reject a valid reservation with an error the client cannot fix.
 */
public interface AirportCatalogPort {

    /**
     * @param codes the codes to check; it can be empty
     * @return the subset of {@code codes} that the master data does not know
     * @throws com.twa.reservations.application.exception.AirportCatalogUnavailableException
     *         if any of the codes could not be resolved either against the
     *         source or against the last known value
     */
    Set<AirportCode> unknown(Collection<AirportCode> codes);
}
