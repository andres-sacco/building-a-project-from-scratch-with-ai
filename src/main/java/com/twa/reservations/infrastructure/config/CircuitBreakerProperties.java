package com.twa.reservations.infrastructure.config;

import java.time.Duration;

/**
 * Thresholds of a circuit. The same fields for the three dependencies, with
 * different values: each number is justified in {@code application.yml} and
 * none of them is the library default.
 *
 * <p>All the fields are optional and are filled in with the default values of
 * <em>that</em> dependency, not with global ones. That is what lets an
 * environment lower only {@code wait-duration-in-open-state} without having to
 * repeat the other eight and without the ones it did not write turning into
 * zero.
 *
 * @param enabled                                turning it off leaves the chain without a circuit, useful to
 *                                               isolate a problem in production without redeploying
 * @param slidingWindowSize                      size of the window, in calls
 * @param minimumNumberOfCalls                   minimum for the threshold to mean something
 * @param failureRateThreshold                   failure percentage that opens it
 * @param slowCallDurationThreshold              from how long a call is "slow"
 * @param slowCallRateThreshold                  percentage of slow calls that opens it
 * @param waitDurationInOpenState                how long it stays open before probing
 * @param permittedCallsInHalfOpenState          probe calls in half-open
 * @param automaticTransitionFromOpenToHalfOpen  recovery does not depend on traffic arriving
 * @param windowMaxAge                           age from which the whole window is discarded
 */
public record CircuitBreakerProperties(
        Boolean enabled,
        Integer slidingWindowSize,
        Integer minimumNumberOfCalls,
        Integer failureRateThreshold,
        Duration slowCallDurationThreshold,
        Integer slowCallRateThreshold,
        Duration waitDurationInOpenState,
        Integer permittedCallsInHalfOpenState,
        Boolean automaticTransitionFromOpenToHalfOpen,
        Duration windowMaxAge) {

    /**
     * Fills in what was not provided with the dependency's default values.
     *
     * @param configured what was read from the configuration, or {@code null}
     * @param defaults   the documented values for this dependency
     */
    public static CircuitBreakerProperties merge(
            CircuitBreakerProperties configured, CircuitBreakerProperties defaults) {
        if (configured == null) {
            return defaults;
        }
        return new CircuitBreakerProperties(
                configured.enabled != null ? configured.enabled : defaults.enabled,
                positive(configured.slidingWindowSize, defaults.slidingWindowSize),
                positive(configured.minimumNumberOfCalls, defaults.minimumNumberOfCalls),
                percentage(configured.failureRateThreshold, defaults.failureRateThreshold),
                configured.slowCallDurationThreshold != null
                        ? configured.slowCallDurationThreshold
                        : defaults.slowCallDurationThreshold,
                percentage(configured.slowCallRateThreshold, defaults.slowCallRateThreshold),
                configured.waitDurationInOpenState != null
                        ? configured.waitDurationInOpenState
                        : defaults.waitDurationInOpenState,
                positive(configured.permittedCallsInHalfOpenState, defaults.permittedCallsInHalfOpenState),
                configured.automaticTransitionFromOpenToHalfOpen != null
                        ? configured.automaticTransitionFromOpenToHalfOpen
                        : defaults.automaticTransitionFromOpenToHalfOpen,
                configured.windowMaxAge != null ? configured.windowMaxAge : defaults.windowMaxAge);
    }

    private static Integer positive(Integer configured, Integer fallback) {
        return configured != null && configured > 0 ? configured : fallback;
    }

    private static Integer percentage(Integer configured, Integer fallback) {
        return configured != null && configured > 0 && configured <= 100 ? configured : fallback;
    }
}
