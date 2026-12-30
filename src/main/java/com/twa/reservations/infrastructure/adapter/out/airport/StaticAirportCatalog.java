package com.twa.reservations.infrastructure.adapter.out.airport;

import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * In-memory airport master data: the "start without a catalog" path.
 *
 * <p>It is used when there is no {@code reservations.airport-catalog.base-url},
 * which is the mode for tests and local startup. It is the same criterion as
 * with Redis and with the broker: the application has to start and be testable
 * without the external dependencies.
 *
 * <p>It resolves the whole set at once, just like the real resolver: that way
 * the chain above (cache, budget, fallback) is the same in both modes and what
 * is tested locally is what runs in production.
 */
public class StaticAirportCatalog implements CityResolver {

    private final Set<String> codes;

    public StaticAirportCatalog(Set<String> codes) {
        this.codes = codes.stream().map(String::toUpperCase).collect(Collectors.toUnmodifiableSet());
    }

    /** The codes the catalog API resolves plus the ones that predate it. */
    public static StaticAirportCatalog withDefaults() {
        return new StaticAirportCatalog(Set.copyOf(Arrays.asList(
                // Cities the catalog API resolves.
                "BUE",
                "MIA",
                "SCL",
                "NYC",
                "PAR",
                "LON",
                // Codes that predate the catalog: useful to start and test.
                "EZE",
                "AEP",
                "COR",
                "MDZ",
                "BRC",
                "GRU",
                "MVD",
                "LIM",
                "BOG",
                "MEX",
                "JFK",
                "MAD",
                "BCN")));
    }

    @Override
    public Map<String, CityResolution> resolve(Collection<String> requested) {
        Map<String, CityResolution> resolutions = new LinkedHashMap<>();
        for (String code : requested) {
            resolutions.put(code, CityResolution.of(code != null && codes.contains(code.toUpperCase())));
        }
        return resolutions;
    }
}
