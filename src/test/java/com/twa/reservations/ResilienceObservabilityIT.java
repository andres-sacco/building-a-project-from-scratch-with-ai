package com.twa.reservations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.twa.reservations.infrastructure.config.ResilienceConfiguration;
import com.twa.reservations.support.AbstractPostgresIT;
import com.twa.reservations.support.SecurityTestSupport;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

/**
 * It is possible to know, without logging into the server, whether a circuit
 * is open and for how long.
 *
 * <p>Before, the answer was no. {@code /actuator/metrics} returns one meter at
 * a time in JSON: it is good for looking, not for alerting, and the threshold
 * alerts the design justifies had nowhere to come from. What this opens is the
 * metrics <em>scrape</em>, not the API surface: the management port is still
 * not published outside, and that here it goes to the same port is a
 * concession to MockMvc, which cannot send requests to two ports.
 */
@AutoConfigureMockMvc
// Without this, Spring Boot's test support turns off ALL the metrics exporters
// except the simple one: the Prometheus registry would not be created and this
// test would verify the absence of what it wants to test.
@AutoConfigureObservability
@DisplayName("Resilience observability")
class ResilienceObservabilityIT extends AbstractPostgresIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private MeterRegistry registry;

    @Test
    @DisplayName("there is a Prometheus registry and the endpoint answers")
    void theScrapeEndpointAnswers() throws Exception {
        assertThat(registry)
                .as("the scrape needs a Prometheus registry, not the simple one of the tests")
                .isInstanceOf(PrometheusMeterRegistry.class);

        mockMvc.perform(get("/actuator/prometheus").with(SecurityTestSupport.asOwner()))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("the state of the three circuits is published with their name")
    void thethreeCircuitStatesArePublished() throws Exception {
        String scrape = mockMvc.perform(get("/actuator/prometheus").with(SecurityTestSupport.asOwner()))
                .andReturn()
                .getResponse()
                .getContentAsString();

        assertThat(scrape).contains("resilience4j_circuitbreaker_state");
        for (String circuit : new String[] {
            ResilienceConfiguration.CATALOG_CIRCUIT,
            ResilienceConfiguration.REDIS_CIRCUIT,
            ResilienceConfiguration.BROKER_CIRCUIT
        }) {
            assertThat(scrape).as("state of circuit '%s'", circuit).contains("name=\"" + circuit + "\"");
        }
    }

    @Test
    @DisplayName("the calls the circuit did NOT permit are published: it is what measures how much it saved")
    void theCallsTheCircuitRefusedArePublished() throws Exception {
        String scrape = mockMvc.perform(get("/actuator/prometheus").with(SecurityTestSupport.asOwner()))
                .andReturn()
                .getResponse()
                .getContentAsString();

        assertThat(scrape).contains("resilience4j_circuitbreaker_calls");
        assertThat(scrape).contains("resilience4j_bulkhead_available_concurrent_calls");
    }

    @Test
    @DisplayName("the meters of our own policy exist: retries, degradation and budget")
    void ourOwnResilienceMetersExist() {
        // "Check the retry metric under load with the dependency down" was
        // impossible: there were only two log.warn calls, and there was also no
        // way to know how many responses went out through the fallback or how
        // old the data was.
        // The retry decorator is only wired with a remote catalog and the
        // relay is off in these tests: their metrics are verified in
        // RetryingCityCatalogClientTest and in CatalogResilienceIT. Here go
        // the ones that always exist.
        assertThat(registry.find("reservations.cache.gets").counters())
                .as("the meter goes OUTSIDE the circuit: with the circuit open the panel "
                        + "has to show degradation, not silence")
                .isNotEmpty();
        assertThat(registry.find("resilience4j.circuitbreaker.state").gauges())
                .as("state of the circuits")
                .isNotEmpty();
        assertThat(registry.find("reservations.outbox.pending").gauge())
                .as("the outbox lag explains the cause when the broker circuit is open")
                .isNotNull();
    }
}
