package com.twa.reservations.infrastructure.adapter.out.airport;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The stub now resolves by set, just like the real resolver: this way the
 * chain above it —cache, budget, fallback— is the same in both modes and what
 * is tested locally is what runs in production.
 */
@DisplayName("StaticAirportCatalog")
class StaticAirportCatalogTest {

    @Test
    @DisplayName("recognizes the airports of the default set")
    void knowsDefaultAirports() {
        StaticAirportCatalog catalog = StaticAirportCatalog.withDefaults();

        assertThat(catalog.resolve(List.of("EZE", "MAD")).values()).allMatch(CityResolution::exists);
    }

    @Test
    @DisplayName("does not recognize an airport that is not in the master list")
    void rejectsUnknownAirport() {
        assertThat(StaticAirportCatalog.withDefaults()
                        .resolve(List.of("ZZZ"))
                        .get("ZZZ")
                        .status())
                .isEqualTo(CityResolution.Status.ABSENT);
    }

    @Test
    @DisplayName("normalizes the codes it receives in the constructor")
    void normalizesConfiguredCodes() {
        StaticAirportCatalog catalog = new StaticAirportCatalog(Set.of("eze"));

        assertThat(catalog.resolve(List.of("EZE")).get("EZE").exists()).isTrue();
    }

    @Test
    @DisplayName("never returns 'unavailable': an in-memory stub does not go down")
    void neverReportsUnavailable() {
        assertThat(StaticAirportCatalog.withDefaults()
                        .resolve(List.of("EZE", "ZZZ"))
                        .values())
                .allMatch(CityResolution::isKnown);
    }

    @Test
    @DisplayName("answers for every requested code, always")
    void answersEveryRequestedCode() {
        assertThat(StaticAirportCatalog.withDefaults().resolve(List.of("EZE", "ZZZ", "MAD")))
                .containsOnlyKeys("EZE", "ZZZ", "MAD");
    }
}
