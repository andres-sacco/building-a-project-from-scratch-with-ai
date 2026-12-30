package com.twa.reservations.infrastructure.resilience;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.twa.reservations.application.exception.AirportCatalogUnavailableException;
import com.twa.reservations.infrastructure.config.CircuitBreakerProperties;
import com.twa.reservations.support.MutableClock;
import com.twa.reservations.support.TestFixtures;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The two things the wrapper adds on top of the library.
 */
@DisplayName("Circuit")
class CircuitTest {

    @Test
    @DisplayName("finding 18: the window expires, so a resolved incident does not decide the next one")
    void theWindowExpires() {
        // The design picks COUNT_BASED for a sound reason: with a time-based
        // window, at 4 AM two failures would be 100% of the window. But the
        // opposite effect was not covered: fifty calls can span several hours
        // overnight, so failures from an ALREADY RESOLVED incident keep the
        // circuit on the verge of opening. The right mix is to count calls
        // and also expire the window.
        MutableClock clock = MutableClock.at(TestFixtures.NOW);
        Circuit circuit = circuit("expiry", clock, Duration.ofMinutes(10));

        // Four failures: one fewer than needed to open.
        for (int i = 0; i < 4; i++) {
            assertThatThrownBy(() -> circuit.execute(CircuitTest::boom))
                    .isInstanceOf(AirportCatalogUnavailableException.class);
        }
        assertThat(circuit.breaker().getMetrics().getNumberOfFailedCalls()).isEqualTo(4);

        // Three hours go by without a single call: what happened overnight no
        // longer says anything about the provider's health now.
        clock.advance(Duration.ofHours(3));

        assertThatThrownBy(() -> circuit.execute(CircuitTest::boom))
                .isInstanceOf(AirportCatalogUnavailableException.class);

        assertThat(circuit.state())
                .as("with the window still alive, this fifth failure would have opened the circuit")
                .isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(circuit.breaker().getMetrics().getNumberOfFailedCalls())
                .as("the window starts from zero")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("the window does NOT expire while the circuit is open: it would shorten the wait time")
    void anOpenCircuitIsNeverReset() {
        MutableClock clock = MutableClock.at(TestFixtures.NOW);
        Circuit circuit = circuit("open-does-not-expire", clock, Duration.ofMinutes(1));

        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> circuit.execute(CircuitTest::boom)).isInstanceOf(RuntimeException.class);
        }
        assertThat(circuit.state()).isEqualTo(CircuitBreaker.State.OPEN);

        clock.advance(Duration.ofHours(1));

        assertThat(circuit.state())
                .as("resetting here would trade the open time for a race with the clock")
                .isEqualTo(CircuitBreaker.State.OPEN);
    }

    @Test
    @DisplayName("disabled by configuration, it lets everything through and counts nothing")
    void aDisabledCircuitLetsEverythingThrough() {
        // Isolating a production problem by taking a circuit out of play
        // should not need a redeploy or different wiring.
        Circuit circuit =
                Circuit.disabled("disabled", CircuitBreakerRegistry.ofDefaults(), MutableClock.at(TestFixtures.NOW));

        for (int i = 0; i < 50; i++) {
            assertThatThrownBy(() -> circuit.execute(CircuitTest::boom)).isInstanceOf(RuntimeException.class);
        }

        assertThat(circuit.isOpen()).isFalse();
    }

    private static Circuit circuit(String name, MutableClock clock, Duration windowMaxAge) {
        CircuitBreakerProperties properties = new CircuitBreakerProperties(
                true, 10, 5, 50, Duration.ofSeconds(10), 100, Duration.ofMinutes(5), 2, false, windowMaxAge);
        return Circuit.of(name, properties, Failures::catalog, CircuitBreakerRegistry.ofDefaults(), clock);
    }

    private static Object boom() {
        throw new AirportCatalogUnavailableException("503");
    }
}
