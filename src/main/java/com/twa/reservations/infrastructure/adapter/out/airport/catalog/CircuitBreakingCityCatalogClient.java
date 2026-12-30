package com.twa.reservations.infrastructure.adapter.out.airport.catalog;

import com.twa.reservations.infrastructure.resilience.Circuit;
import java.util.Objects;
import java.util.Optional;

/**
 * The city catalog circuit.
 *
 * <p><strong>It goes outside the retry</strong>, which is the ordering decision
 * with the most consequences and the one this design explicitly justifies:
 *
 * <ul>
 *   <li>With the retry inside, the unit the circuit counts is <em>resolving a
 *       city</em>, with its up to two attempts included: an unlucky request is
 *       worth one vote. With the retry outside, each HTTP attempt would be a
 *       vote and a single network event would weigh double or triple depending
 *       on how many attempts are configured that day, so "50 % failure" would
 *       stop meaning "half of the resolutions fail" and mean "half of the
 *       packets fail".</li>
 *   <li>And the decisive reason: with the circuit inside, an
 *       <strong>open</strong> circuit would spin the retry loop over the
 *       circuit's own rejection, sleeping backoff for nothing. With the circuit
 *       outside, an open circuit short-circuits the whole retry and the call
 *       costs microseconds, which is exactly what we are buying.</li>
 * </ul>
 *
 * <p>The price, stated plainly: the circuit only sees the failures that
 * survived the retry, so it opens later. That is offset with a low minimum
 * number of calls (20, ≈ 3 itineraries) and by counting slow calls, which show
 * up before failures.
 *
 * <p><strong>A {@code 404} does not open the circuit</strong>, and that is not
 * an exception written here: the HTTP client returns "that city does not exist"
 * as an empty {@code Optional}, which for the circuit is a successful call.
 * What is not an exception cannot count as a failure, and that is why a burst
 * of mistyped codes cannot stop healthy traffic.
 *
 * <p>The open circuit rejection comes out as {@code CallNotPermittedException}
 * and {@link CatalogCityResolver} translates it; it is the class right above
 * and the last infrastructure one before the fallback: the library reaches
 * neither the port nor the application.
 */
public class CircuitBreakingCityCatalogClient implements CityCatalogClient {

    private final CityCatalogClient delegate;
    private final Circuit circuit;

    public CircuitBreakingCityCatalogClient(CityCatalogClient delegate, Circuit circuit) {
        this.delegate = Objects.requireNonNull(delegate, "Delegate is required");
        this.circuit = Objects.requireNonNull(circuit, "Circuit is required");
    }

    @Override
    public Optional<CatalogCity> findByCode(String code) {
        return circuit.execute(() -> delegate.findByCode(code));
    }
}
