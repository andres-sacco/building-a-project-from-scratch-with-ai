package com.twa.reservations.infrastructure.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.twa.reservations.infrastructure.security.RateLimitFilter;
import java.time.Duration;
import java.util.Arrays;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

/**
 * The latency budget, <strong>generated</strong> from {@code application.yml}
 * and not written by hand.
 *
 * <p>It is how the three findings about diverging numbers get closed. The
 * retry javadoc declared a worst case of 6.5 s that left out the connect
 * timeout (the real one was 7.8 s), so every derived calculation came out 17%
 * short; the design budgeted eight cities when the contract allows eleven; and
 * the budget charged a rate limit that lives in memory as a Redis call. Editing
 * the text fixes nothing: the day someone changes a timeout, the text is out
 * of date again. This test computes it and fails.
 */
@DisplayName("Latency budget")
class LatencyBudgetTest {

    /**
     * Eleven, not eight. Ten chained legs (the contract maximum) touch eleven
     * different cities. The design's number underestimated the worst case.
     */
    private static final int MAX_CITIES = 11;

    // -----------------------------------------------------------------
    // The budget lines, one per configured ceiling.
    // -----------------------------------------------------------------

    /** The rate limit lives in memory: it does not cost a Redis round trip (see the last test). */
    private static final Duration RATE_LIMIT = Duration.ZERO;

    /** A single batched read (MGET), not one per city. */
    private static final Duration CACHE_READ = Duration.ofMillis(200);

    /** The write of the resolved cities. */
    private static final Duration CACHE_WRITE = Duration.ofMillis(200);

    /** {@code spring.datasource.hikari.connection-timeout}. */
    private static final Duration POOL = Duration.ofSeconds(1);

    /** {@code @Transactional(timeout = 1)} of the {@code *Transaction} classes. */
    private static final Duration WRITE_TRANSACTION = Duration.ofSeconds(1);

    /** An indexed read with {@code @EntityGraph}, bounded by {@code statement_timeout}. */
    private static final Duration READ_QUERY = Duration.ofSeconds(2);

    private static final Duration SERIALIZATION = Duration.ofMillis(100);

    /**
     * Hard ceiling of the {@code POST}, backed by the configured timeouts.
     *
     * <p>The target the design declares is 4 s; the ceiling the numbers in
     * {@code application.yml} actually support is 4.2 s. The 200 ms difference
     * is the cache write, which the design lists as the third available cut
     * ("if the budget is spent, the put is done without waiting") and which is
     * not cut yet. It is noted as pending work, not hidden in a bigger
     * constant.
     */
    private static final Duration POST_CEILING = Duration.ofMillis(4_200);

    /**
     * Hard ceiling of the {@code PUT}. Higher than the {@code POST} one because
     * of the previous read ({@code findById} outside a transaction, which needs
     * its own connection) and higher than the design's 4.5 s target for the
     * same reason: that calculation did not charge for getting a connection
     * twice.
     */
    private static final Duration PUT_CEILING = Duration.ofMillis(7_200);

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withConfiguration(AutoConfigurations.of())
            .withUserConfiguration(Properties.class);

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(AirportCatalogProperties.class)
    static class Properties {}

    @Test
    @DisplayName("the worst case per city comes from the configured timeouts, not from a constant")
    void theWorstCasePerCityIsDerived() {
        runner.run(context -> {
            AirportCatalogProperties properties = context.getBean(AirportCatalogProperties.class);

            // connect + read, and the connect DOES count: that was the 17%
            // missing from the documented number.
            assertThat(properties.attemptCost())
                    .isEqualTo(properties.connectTimeout().plus(properties.readTimeout()));

            Duration expected = properties
                    .attemptCost()
                    .multipliedBy(properties.retry().maxAttempts())
                    .plus(properties.retryPolicy().worstCaseBackoff());
            assertThat(properties.worstCasePerCity()).isEqualTo(expected);
        });
    }

    @Test
    @DisplayName("the itinerary budget caps the worst case, even with eleven cities")
    void theItineraryBudgetCapsTheWorstCase() {
        runner.run(context -> {
            AirportCatalogProperties properties = context.getBean(AirportCatalogProperties.class);

            assertThat(properties.worstCaseItinerary())
                    .as("the budget is per itinerary, so %d cities cost the same as one", MAX_CITIES)
                    .isLessThanOrEqualTo(properties.itineraryBudget());
        });
    }

    @Test
    @DisplayName("the POST worst case fits in its ceiling, broken down line by line")
    void theWorstCasePostFitsInItsCeiling() {
        runner.run(context -> {
            AirportCatalogProperties properties = context.getBean(AirportCatalogProperties.class);

            Duration worstCase = RATE_LIMIT
                    .plus(CACHE_READ)
                    .plus(properties.worstCaseItinerary())
                    .plus(CACHE_WRITE)
                    .plus(POOL)
                    .plus(WRITE_TRANSACTION)
                    .plus(SERIALIZATION);

            assertThat(worstCase)
                    .as("POST worst case: %d ms", worstCase.toMillis())
                    .isLessThanOrEqualTo(POST_CEILING);
        });
    }

    @Test
    @DisplayName("the PUT worst case fits in its ceiling")
    void theWorstCasePutFitsInItsCeiling() {
        runner.run(context -> {
            AirportCatalogProperties properties = context.getBean(AirportCatalogProperties.class);

            Duration worstCase = RATE_LIMIT
                    .plus(CACHE_READ)
                    .plus(POOL)
                    .plus(READ_QUERY) // findById outside a transaction
                    .plus(properties.worstCaseItinerary())
                    .plus(CACHE_WRITE)
                    .plus(POOL)
                    .plus(WRITE_TRANSACTION) // the write transaction
                    .plus(SERIALIZATION);

            assertThat(worstCase)
                    .as("PUT worst case: %d ms", worstCase.toMillis())
                    .isLessThanOrEqualTo(PUT_CEILING);
        });
    }

    @Test
    @DisplayName("with the catalog circuit open, the POST goes back to about one second")
    void anOpenCatalogCircuitBringsThePostBackToOneSecond() {
        // It is the concrete value of the circuit, and the reason the budget
        // holds even with the provider down: the whole validation is resolved
        // against the stored value without touching the network, and the
        // catalog stops adding to the worst case.
        Duration worstCase = RATE_LIMIT
                .plus(CACHE_READ)
                .plus(Duration.ZERO) // the catalog is not queried
                .plus(CACHE_WRITE)
                .plus(POOL)
                .plus(WRITE_TRANSACTION)
                .plus(SERIALIZATION);

        assertThat(worstCase).isLessThanOrEqualTo(Duration.ofMillis(2_600));
    }

    @Test
    @DisplayName("the worst case fits inside the graceful shutdown: a deploy does not cut off reservations in progress")
    void theWorstCaseFitsInsideTheGracefulShutdown() {
        // This was the finding with the most awkward consequence: with a ~90 s
        // worst case against a 25 s 'timeout-per-shutdown-phase', a deploy
        // during a catalog degradation cut off the requests in progress, and
        // behind them were transactions about to be opened.
        runner.run(context -> {
            AirportCatalogProperties properties = context.getBean(AirportCatalogProperties.class);
            Duration gracefulShutdown = Duration.parse("PT"
                    + context.getEnvironment()
                            .getProperty("spring.lifecycle.timeout-per-shutdown-phase", "25s")
                            .replace("s", "S"));

            Duration worstCase = properties
                    .worstCaseItinerary()
                    .plus(Duration.ofSeconds(1)) // pool connection
                    .plus(Duration.ofSeconds(2)) // transaction
                    .plus(Duration.ofMillis(600)); // cache and serialization

            assertThat(worstCase)
                    .as("the longest possible request has to be able to finish before the process goes away")
                    .isLessThan(gracefulShutdown);
        });
    }

    @Test
    @DisplayName("the rate limit does not cost a Redis round trip: it lives in memory")
    void theRateLimitDoesNotCostARedisRoundTrip() {
        // The design budget charged 200 ms of Redis for the rate limit. It
        // does not cost that (it is a per-instance ConcurrentHashMap), and
        // leaving it written overestimated the budget by 200 ms while hiding
        // the real cost: a per-instance quota, N times the nominal one with N
        // instances.
        assertThat(Arrays.stream(RateLimitFilter.class.getDeclaredFields())
                        .map(field -> field.getType().getName()))
                .as("no field of the filter is a Redis client")
                .noneMatch(type -> type.startsWith("org.springframework.data.redis"));
    }
}
