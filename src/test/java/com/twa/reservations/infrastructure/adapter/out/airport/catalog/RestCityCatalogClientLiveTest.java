package com.twa.reservations.infrastructure.adapter.out.airport.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;

/**
 * Contract test against the real catalog, the one in {@code compose.yaml}.
 *
 * <p>Off by default: the build cannot depend on an external service. It is
 * run by hand when we need to confirm that what we assume about the provider
 * is still true:
 *
 * <pre>{@code
 * docker compose up -d api-catalog
 * ./mvnw test -Dtest=RestCityCatalogClientLiveTest -Dcatalog.live=true
 * }</pre>
 *
 * <p>It exists for a concrete reason: the tests with a simulated server check
 * what we <em>believe</em> the API returns, and this is where we found out it
 * does not match the published contract —an unknown code returns an empty
 * 200, not a 404—. A mock would never have warned us.
 */
@EnabledIfSystemProperty(named = "catalog.live", matches = "true")
@DisplayName("RestCityCatalogClient against the real catalog")
class RestCityCatalogClientLiveTest {

    private static final String BASE_URL = "http://localhost:6070/api/flights/catalog";

    private final CityCatalogClient client =
            new RestCityCatalogClient(RestClient.builder().baseUrl(BASE_URL).build());

    @Test
    @DisplayName("a city that exists is resolved")
    void resolvesKnownCity() {
        assertThat(client.findByCode("BUE")).hasValueSatisfying(city -> {
            assertThat(city.code()).isEqualTo("BUE");
            assertThat(city.name()).isEqualTo("Buenos Aires");
        });
    }

    @Test
    @DisplayName("a code the catalog does not know does not exist")
    void doesNotResolveUnknownCode() {
        assertThat(client.findByCode("ZZZ")).isEmpty();
    }

    @Test
    @DisplayName("an airport code is not a city: the catalog does not know it")
    void doesNotResolveAirportCode() {
        assertThat(client.findByCode("EZE")).isEmpty();
    }

    /**
     * Sentinel for the contract violation: today the service answers 200 with
     * no body for an unknown code, and that is where the "does not exist" of
     * the two tests above comes from. The day it returns the 404 the contract
     * promises, this test fails: that is the signal to go back to the strict
     * reading —empty = error— without losing the "does not exist".
     */
    @Test
    @DisplayName("sentinel: 'does not exist' still arrives as an empty 200, not as a 404")
    void unknownCodeStillAnswersEmpty200() {
        ResponseEntity<String> response =
                RestClient.create().get().uri(BASE_URL + "/city/ZZZ").retrieve().toEntity(String.class);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody()).isNull();
    }
}
