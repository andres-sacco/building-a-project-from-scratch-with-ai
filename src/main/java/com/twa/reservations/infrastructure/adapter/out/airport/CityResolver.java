package com.twa.reservations.infrastructure.adapter.out.airport;

import java.util.Collection;
import java.util.Map;

/**
 * Resolves a set of codes against the source, without cache and without
 * fallback.
 *
 * <p>It is the internal boundary of the catalog adapter: above it is
 * {@code CachingAirportCatalog}, which implements the port and decides what to
 * answer; below it, the budget, the circuit, the bulkhead, the retry and the
 * HTTP client.
 *
 * <p>It returns a map and does not throw: a failure for one city is
 * {@link CityResolution.Status#UNAVAILABLE} for that city and does not
 * invalidate the others. Whether that can be covered with a stale value or
 * has to go out as a {@code 503} is decided by the layer above, which is the
 * only one that knows what is stored.
 */
@FunctionalInterface
public interface CityResolver {

    /**
     * @param codes uppercase codes; may be empty
     * @return one entry for each requested code, always
     */
    Map<String, CityResolution> resolve(Collection<String> codes);
}
