package com.twa.reservations.infrastructure.adapter.out.airport.catalog;

import com.twa.reservations.application.exception.AirportCatalogIntegrationException;
import com.twa.reservations.application.exception.AirportCatalogUnavailableException;
import java.util.Optional;

/**
 * Client of the catalog API ({@code GET /city/{code}}).
 *
 * <p>It is an interface of the adapter itself and not an application port: the
 * port is {@link com.twa.reservations.application.port.out.AirportCatalogPort},
 * which talks about "exists or does not exist". This interface lives one step
 * below, so the HTTP translation can be tested against a simulated server and
 * the transport (or the provider) can be replaced without touching the class
 * that implements the port.
 *
 * <h2>Failure contract</h2>
 * The "empty" result is the catalog saying it does not know the code: a 404
 * according to the published contract, or a 200 with no body, which is how the
 * service answers today. Everything else is an exception, because confusing
 * "does not exist" with "could not ask" is what later turns into a reservation
 * rejected over data that was actually valid.
 *
 * <p>A body that is present but does not meet the contract does not count as
 * "empty": that fails.
 */
public interface CityCatalogClient {

    /**
     * @param code code of the city to resolve (for example {@code BUE})
     * @return the city if the API answered 200; empty if it answered 404
     * @throws AirportCatalogUnavailableException  if the API answered 5xx or 429,
     *                                             or if the connection failed (transient failure)
     * @throws AirportCatalogIntegrationException  if it answered another 4xx (credential,
     *                                             permissions, malformed request) or a body that
     *                                             does not meet the contract: unreadable or
     *                                             without {@code code}
     */
    Optional<CatalogCity> findByCode(String code);
}
