package com.twa.reservations.infrastructure.adapter.out.airport.catalog;

import com.twa.reservations.application.exception.AirportCatalogIntegrationException;
import com.twa.reservations.application.exception.AirportCatalogThrottledException;
import com.twa.reservations.application.exception.AirportCatalogUnavailableException;
import com.twa.reservations.infrastructure.adapter.out.airport.CityResolution;
import com.twa.reservations.infrastructure.adapter.out.airport.CityResolver;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Bridge between the chain of HTTP clients and the set resolver.
 *
 * <p>It does two things, and both are boundary concerns:
 *
 * <ol>
 *   <li><strong>It translates the library rejection.</strong> It is the last
 *       class that sees {@code CallNotPermittedException} and
 *       {@code BulkheadFullException}: from here up there is only
 *       {@link CityResolution} and exceptions from the application vocabulary.
 *       That way the resilience library reaches neither the port nor the use
 *       case, and the REST error handler does not have to learn new
 *       types.</li>
 *   <li><strong>It turns a failure into a per-city result</strong>, with its
 *       reason. The reason ends up as a tag of the degradation metric: without
 *       it, "stale data was served" does not tell apart the open circuit, the
 *       exhausted attempts and the expired budget, which are three different
 *       problems with three different fixes.</li>
 * </ol>
 *
 * <p>The exception that is <strong>not</strong> turned into a result is
 * {@link AirportCatalogIntegrationException}: an expired credential or a body
 * outside the contract is the case no automatic mechanism resolves. Covering
 * it with stale data would leave it invisible for the whole hours of the grace
 * window, which is precisely the finding this change fixes. It goes up, is
 * counted separately and reaches a person.
 */
public class CatalogCityResolver implements CityResolver {

    /** Catalog errors by class. {@code kind=integration} is the one that alerts. */
    public static final String ERRORS = "reservations.catalog.errors";

    public static final String CIRCUIT_OPEN = "circuit_open";
    public static final String BULKHEAD_FULL = "bulkhead_full";
    public static final String THROTTLED = "throttled";
    public static final String RETRIES_EXHAUSTED = "retries_exhausted";

    /**
     * The failure that needs a person: expired credential, permissions, body
     * outside the contract. It is the series on which the design justifies an
     * alert that wakes someone up, and that is why it has its own tag.
     */
    public static final String INTEGRATION = "integration";

    private final CityCatalogClient client;
    private final MeterRegistry registry;

    public CatalogCityResolver(CityCatalogClient client, MeterRegistry registry) {
        this.client = Objects.requireNonNull(client, "Catalog client is required");
        this.registry = Objects.requireNonNull(registry, "Meter registry is required");
    }

    @Override
    public Map<String, CityResolution> resolve(Collection<String> codes) {
        Map<String, CityResolution> resolutions = new LinkedHashMap<>();
        for (String code : codes) {
            resolutions.put(code, resolveOne(code));
        }
        return resolutions;
    }

    private CityResolution resolveOne(String code) {
        try {
            return CityResolution.of(client.findByCode(code).isPresent());
        } catch (CallNotPermittedException e) {
            count(CIRCUIT_OPEN);
            return CityResolution.unavailable(CIRCUIT_OPEN);
        } catch (BulkheadFullException e) {
            count(BULKHEAD_FULL);
            return CityResolution.unavailable(BULKHEAD_FULL);
        } catch (AirportCatalogThrottledException e) {
            count(THROTTLED);
            return CityResolution.unavailable(THROTTLED);
        } catch (AirportCatalogUnavailableException e) {
            count(RETRIES_EXHAUSTED);
            return CityResolution.unavailable(RETRIES_EXHAUSTED);
        } catch (AirportCatalogIntegrationException e) {
            // Counted and rethrown: there is no fallback for this. See the javadoc.
            count(INTEGRATION);
            throw e;
        }
    }

    private void count(String kind) {
        Counter.builder(ERRORS)
                .tags(Tags.of("kind", kind))
                .description("City catalog failures, by class")
                .register(registry)
                .increment();
    }
}
