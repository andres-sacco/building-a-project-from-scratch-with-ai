package com.twa.reservations.infrastructure.adapter.out.airport.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.twa.reservations.application.exception.AirportCatalogIntegrationException;
import com.twa.reservations.application.exception.AirportCatalogThrottledException;
import com.twa.reservations.application.exception.AirportCatalogUnavailableException;
import com.twa.reservations.infrastructure.config.CircuitBreakerProperties;
import com.twa.reservations.infrastructure.resilience.Circuit;
import com.twa.reservations.infrastructure.resilience.Failures;
import com.twa.reservations.support.MutableClock;
import com.twa.reservations.support.TestFixtures;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The catalog circuit: when it opens, when it does not, and how it closes on
 * its own.
 *
 * <p>No network and no real waiting, except where time <em>is</em> what is
 * being tested —automatic recovery—, and there with a 150 ms wait instead of
 * the 5 s used in production.
 */
@DisplayName("City catalog circuit")
class CircuitBreakingCityCatalogClientTest {

    private static final CatalogCity BUE = new CatalogCity("BUE", "Buenos Aires");

    private final AtomicInteger calls = new AtomicInteger();

    @Test
    @DisplayName("opens when it reaches the threshold, and NOT before")
    void opensAtTheThresholdAndNotBefore() {
        // Minimum 5 calls, 50% failure rate. With four failures the circuit
        // does not have enough data to decide: opening there would stop the
        // traffic because of one unlucky burst from a single request.
        Failing delegate = new Failing();
        Circuit circuit = circuit("threshold", 10, 5, 50, Duration.ofSeconds(30));
        CityCatalogClient client = new CircuitBreakingCityCatalogClient(delegate, circuit);

        for (int i = 0; i < 4; i++) {
            assertThatThrownBy(() -> client.findByCode("BUE")).isInstanceOf(AirportCatalogUnavailableException.class);
        }
        assertThat(circuit.state())
                .as("with 4 of the 5 minimum calls the circuit cannot decide yet")
                .isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(delegate.calls()).isEqualTo(4);

        assertThatThrownBy(() -> client.findByCode("BUE")).isInstanceOf(AirportCatalogUnavailableException.class);

        assertThat(circuit.state())
                .as("the fifth call completes the minimum with a 100% failure rate")
                .isEqualTo(CircuitBreaker.State.OPEN);
    }

    @Test
    @DisplayName("when open, not a single call reaches the delegate: that is what we are buying")
    void doesNotTouchTheDelegateWhileOpen() {
        Failing delegate = new Failing();
        Circuit circuit = circuit("open", 10, 5, 50, Duration.ofSeconds(30));
        CityCatalogClient client = new CircuitBreakingCityCatalogClient(delegate, circuit);

        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> client.findByCode("BUE")).isInstanceOf(RuntimeException.class);
        }
        int afterOpening = delegate.calls();

        for (int i = 0; i < 20; i++) {
            assertThatThrownBy(() -> client.findByCode("BUE")).isInstanceOf(CallNotPermittedException.class);
        }

        assertThat(delegate.calls())
                .as("twenty more requests and the provider that is down received none")
                .isEqualTo(afterOpening);
    }

    @Test
    @DisplayName("a 404 from the catalog does NOT open the circuit")
    void aNotFoundNeverOpensTheCircuit() {
        // "That city does not exist" is a business answer and the provider
        // is healthy: the HTTP client returns it as an empty Optional, which
        // for the circuit is a successful call. If it counted, a burst of
        // mistyped codes would stop the traffic just when everything works.
        Circuit circuit = circuit("404", 10, 5, 50, Duration.ofSeconds(30));
        CityCatalogClient client = new CircuitBreakingCityCatalogClient(
                code -> {
                    calls.incrementAndGet();
                    return Optional.empty();
                },
                circuit);

        for (int i = 0; i < 30; i++) {
            assertThat(client.findByCode("ZZZ")).isEmpty();
        }

        assertThat(circuit.state()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(calls.get()).isEqualTo(30);
    }

    @Test
    @DisplayName("a permanent failure does not open it either: a generic 503 would hide the expired credential")
    void aPermanentFailureNeverOpensTheCircuit() {
        Circuit circuit = circuit("permanent", 10, 5, 50, Duration.ofSeconds(30));
        CityCatalogClient client = new CircuitBreakingCityCatalogClient(
                code -> {
                    throw new AirportCatalogIntegrationException("401 from the catalog");
                },
                circuit);

        for (int i = 0; i < 20; i++) {
            assertThatThrownBy(() -> client.findByCode("BUE")).isInstanceOf(AirportCatalogIntegrationException.class);
        }

        assertThat(circuit.state())
                .as("the failure that needs a person has to remain visible, not be hidden behind a 503")
                .isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    @DisplayName("a 429 DOES open it: the provider is really asking us to stop")
    void throttlingOpensTheCircuit() {
        Circuit circuit = circuit("429", 10, 5, 50, Duration.ofSeconds(30));
        CityCatalogClient client = new CircuitBreakingCityCatalogClient(
                code -> {
                    throw new AirportCatalogThrottledException("429");
                },
                circuit);

        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> client.findByCode("BUE")).isInstanceOf(RuntimeException.class);
        }

        assertThat(circuit.state()).isEqualTo(CircuitBreaker.State.OPEN);
    }

    @Test
    @DisplayName("closes again on its own when the dependency recovers, with no restart or intervention")
    void closesByItselfWhenTheDependencyRecovers() {
        AtomicReference<Boolean> healthy = new AtomicReference<>(false);
        // 150 ms instead of the 5 s used in production, and automatic
        // transition turned on: recovery cannot depend on traffic arriving,
        // because a circuit that opened just when the traffic dropped would
        // stay open until the next request.
        Circuit circuit = circuit("recovery", 10, 5, 50, Duration.ofMillis(150));
        CityCatalogClient client = new CircuitBreakingCityCatalogClient(
                code -> {
                    if (!healthy.get()) {
                        throw new AirportCatalogUnavailableException("503");
                    }
                    return Optional.of(BUE);
                },
                circuit);

        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> client.findByCode("BUE")).isInstanceOf(RuntimeException.class);
        }
        assertThat(circuit.state()).isEqualTo(CircuitBreaker.State.OPEN);

        Awaitility.await().atMost(Duration.ofSeconds(3)).until(() -> circuit.state() == CircuitBreaker.State.HALF_OPEN);

        healthy.set(true);
        // Two trial calls: that is the 'permitted-calls-in-half-open-state'
        // of this test circuit.
        assertThat(client.findByCode("BUE")).contains(BUE);
        assertThat(client.findByCode("BUE")).contains(BUE);

        Awaitility.await().atMost(Duration.ofSeconds(3)).until(() -> circuit.state() == CircuitBreaker.State.CLOSED);
    }

    private static Circuit circuit(String name, int window, int minimum, int failureRate, Duration open) {
        CircuitBreakerProperties properties = new CircuitBreakerProperties(
                true, window, minimum, failureRate, Duration.ofSeconds(10), 100, open, 2, true, Duration.ofHours(1));
        return Circuit.of(
                name,
                properties,
                Failures::catalog,
                CircuitBreakerRegistry.ofDefaults(),
                MutableClock.at(TestFixtures.NOW));
    }

    private static final class Failing implements CityCatalogClient {

        private final AtomicInteger calls = new AtomicInteger();

        int calls() {
            return calls.get();
        }

        @Override
        public Optional<CatalogCity> findByCode(String code) {
            calls.incrementAndGet();
            throw new AirportCatalogUnavailableException("The catalog answered 503");
        }
    }
}
