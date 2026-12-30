package com.twa.reservations.infrastructure.resilience;

import com.twa.reservations.infrastructure.config.CircuitBreakerProperties;
import com.twa.reservations.infrastructure.logging.LogFields;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A circuit, with the two things the library does not provide out of the box
 * and this design needs.
 *
 * <p><strong>1. The window expires.</strong> The three circuits are
 * {@code COUNT_BASED} because the traffic is irregular: with a time window, at
 * 4 AM two failures would be 100% of the window. But counting without
 * expiring has the opposite flaw, and it was not covered: fifty calls can span
 * several hours in the early morning, so failures from an incident that is
 * <em>already resolved</em> keep the circuit on the edge of opening, and old
 * successes keep it from opening during a new one. Here the two things are
 * combined: calls are counted, and if more than {@code window-max-age} went by
 * without any, the whole window is discarded before recording the next one. It
 * is discarded only with the circuit {@code CLOSED}: doing it in {@code OPEN}
 * would shorten the open time and in {@code HALF_OPEN} it would lose the
 * result of the probes.
 *
 * <p><strong>2. The transitions are visible.</strong> Each state change leaves
 * a {@code WARN} with the name of the circuit and both ends of the transition.
 * The state metric is published by the Micrometer binder; the log is what lets
 * you reconstruct the incident afterwards, which is when it is needed.
 *
 * <p>This class is the <strong>only</strong> one the rest of the
 * infrastructure uses to talk to the library: the decorators do not import
 * {@code CircuitBreakerConfig} nor the registry.
 */
public final class Circuit {

    private static final Logger log = LoggerFactory.getLogger(Circuit.class);

    private final CircuitBreaker breaker;
    private final Duration windowMaxAge;
    private final Clock clock;
    private final AtomicLong lastCallAt;

    private Circuit(CircuitBreaker breaker, Duration windowMaxAge, Clock clock) {
        this.breaker = Objects.requireNonNull(breaker, "The circuit is required");
        this.windowMaxAge = Objects.requireNonNull(windowMaxAge, "The maximum age of the window is required");
        this.clock = Objects.requireNonNull(clock, "The clock is required");
        this.lastCallAt = new AtomicLong(clock.millis());
    }

    /**
     * Builds the circuit with the configured thresholds and the failure
     * classifier of its dependency.
     *
     * @param classifier the same one the retry uses: it is what guarantees
     *                   that the circuit cannot count something different from
     *                   what is retried
     */
    public static Circuit of(
            String name,
            CircuitBreakerProperties properties,
            Function<Throwable, FailureClassification> classifier,
            CircuitBreakerRegistry registry,
            Clock clock) {
        Objects.requireNonNull(name, "The circuit name is required");
        Objects.requireNonNull(properties, "The thresholds are required");

        CircuitBreakerConfig config = CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(properties.slidingWindowSize())
                .minimumNumberOfCalls(properties.minimumNumberOfCalls())
                .failureRateThreshold(properties.failureRateThreshold())
                .slowCallDurationThreshold(properties.slowCallDurationThreshold())
                .slowCallRateThreshold(properties.slowCallRateThreshold())
                .waitDurationInOpenState(properties.waitDurationInOpenState())
                .permittedNumberOfCallsInHalfOpenState(properties.permittedCallsInHalfOpenState())
                // The constraint "an open circuit cannot be permanent": without
                // this, going back to half-open depends on a call arriving, and
                // a circuit that opened right when traffic dropped would stay
                // open until the next request.
                .automaticTransitionFromOpenToHalfOpenEnabled(properties.automaticTransitionFromOpenToHalfOpen())
                .recordException(Failures.countsFor(classifier))
                .build();

        CircuitBreaker breaker = registry.circuitBreaker(name, config);
        breaker.getEventPublisher()
                .onStateTransition(event -> log.atWarn()
                        .addKeyValue(LogFields.EVENT, LogFields.CIRCUIT_STATE)
                        .addKeyValue("circuit", name)
                        .addKeyValue(
                                "state.from",
                                event.getStateTransition().getFromState().name())
                        .addKeyValue(
                                "state.to",
                                event.getStateTransition().getToState().name())
                        .log("Circuit state transition"));

        // All the configuration in fields and not in prose: before, it was a
        // sentence from which not a single value could be filtered, and these
        // are the thresholds compared against what the circuit is really
        // doing.
        log.atInfo()
                .addKeyValue(LogFields.EVENT, LogFields.STARTUP_WIRING)
                .addKeyValue("component", "circuit")
                .addKeyValue("circuit", name)
                .addKeyValue("circuit.windowSize", properties.slidingWindowSize())
                .addKeyValue("circuit.minimumCalls", properties.minimumNumberOfCalls())
                .addKeyValue("circuit.failureRateThreshold", properties.failureRateThreshold())
                .addKeyValue("circuit.slowCallRateThreshold", properties.slowCallRateThreshold())
                .addKeyValue(
                        "circuit.slowCallDurationMs",
                        properties.slowCallDurationThreshold().toMillis())
                .addKeyValue(
                        "circuit.openSeconds",
                        properties.waitDurationInOpenState().toSeconds())
                .addKeyValue("circuit.halfOpenCalls", properties.permittedCallsInHalfOpenState())
                .addKeyValue(
                        "circuit.windowMaxAgeMinutes", properties.windowMaxAge().toMinutes())
                .log("Circuit configured");

        return new Circuit(breaker, properties.windowMaxAge(), clock);
    }

    /**
     * A disabled circuit: it lets everything through and counts nothing.
     *
     * <p>It exists so that {@code reservations.*.circuit-breaker.enabled=false}
     * is a real option and not an {@code if} branch spread across the
     * decorators. Isolating a problem in production by taking a circuit out of
     * play should not need a redeploy nor a different wiring.
     */
    public static Circuit disabled(String name, CircuitBreakerRegistry registry, Clock clock) {
        CircuitBreaker breaker = registry.circuitBreaker(name, CircuitBreakerConfig.ofDefaults());
        breaker.transitionToDisabledState();
        log.atWarn()
                .addKeyValue(LogFields.EVENT, LogFields.STARTUP_WIRING)
                .addKeyValue("component", "circuit")
                .addKeyValue("circuit", name)
                .addKeyValue("circuit.enabled", false)
                .log("Circuit OFF by configuration: calls go through without being counted");
        return new Circuit(breaker, Duration.ofDays(365), clock);
    }

    /**
     * Executes the call under the circuit.
     *
     * @throws io.github.resilience4j.circuitbreaker.CallNotPermittedException
     *         if the circuit is open. Each decorator translates it into the
     *         exception of its port: the library does not cross upward.
     */
    public <T> T execute(Supplier<T> action) {
        expireStaleWindow();
        return breaker.executeSupplier(action);
    }

    /** The current state, for the gates that check before working. */
    public CircuitBreaker.State state() {
        expireStaleWindow();
        return breaker.getState();
    }

    public boolean isOpen() {
        return state() == CircuitBreaker.State.OPEN;
    }

    public boolean isHalfOpen() {
        return state() == CircuitBreaker.State.HALF_OPEN;
    }

    public String name() {
        return breaker.getName();
    }

    /** Only for tests and for manual operation. */
    public CircuitBreaker breaker() {
        return breaker;
    }

    private void expireStaleWindow() {
        long now = clock.millis();
        long previous = lastCallAt.getAndSet(now);
        if (now - previous <= windowMaxAge.toMillis()) {
            return;
        }
        if (breaker.getState() != CircuitBreaker.State.CLOSED) {
            return;
        }
        log.atInfo()
                .addKeyValue(LogFields.EVENT, LogFields.CIRCUIT_STATE)
                .addKeyValue("circuit", breaker.getName())
                .addKeyValue(LogFields.REASON, "stale_window")
                .addKeyValue("circuit.windowMaxAgeMinutes", windowMaxAge.toMinutes())
                .log("The circuit window went stale: it is discarded");
        breaker.reset();
    }
}
