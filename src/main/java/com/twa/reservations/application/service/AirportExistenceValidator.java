package com.twa.reservations.application.service;

import com.twa.reservations.application.exception.UnknownAirportException;
import com.twa.reservations.application.port.out.AirportCatalogPort;
import com.twa.reservations.domain.model.AirportCode;
import com.twa.reservations.domain.model.Itinerary;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Checks that every airport in the itinerary exists in the master data.
 *
 * <p>It lives in the application and not in the domain because it needs the
 * master data, which is an external dependency: the domain validates the
 * <em>shape</em> of a code ({@link AirportCode}), the application validates its
 * <em>existence</em>.
 *
 * <p>It delegates the whole set in a single call to the port. It used to walk
 * the airports one by one, and that loop was the structural reason why an
 * itinerary of eleven cities against a degraded catalog cost the sum of eleven
 * worst cases. How the set is resolved (in parallel, with a cache, with a
 * circuit, with a budget) is the adapter's problem; here it is not known and
 * there is no need to know it.
 */
@Component
public class AirportExistenceValidator {

    private final AirportCatalogPort airportCatalog;

    public AirportExistenceValidator(AirportCatalogPort airportCatalog) {
        this.airportCatalog = Objects.requireNonNull(airportCatalog);
    }

    /**
     * @throws UnknownAirportException if any of the codes does not exist
     * @throws com.twa.reservations.application.exception.AirportCatalogUnavailableException
     *         if it could not be found out
     */
    public void validate(Itinerary itinerary) {
        Objects.requireNonNull(itinerary, "The itinerary is required");

        Set<AirportCode> airports = itinerary.airports();
        Set<AirportCode> unknown = airportCatalog.unknown(airports);
        if (unknown == null || unknown.isEmpty()) {
            return;
        }
        // Reordered according to the itinerary so that the error message names
        // the cities in the order in which the user wrote them.
        List<AirportCode> ordered = airports.stream().filter(unknown::contains).toList();
        throw new UnknownAirportException(ordered.isEmpty() ? List.copyOf(unknown) : ordered);
    }
}
