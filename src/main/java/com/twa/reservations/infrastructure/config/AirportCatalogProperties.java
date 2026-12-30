package com.twa.reservations.infrastructure.config;

import com.twa.reservations.infrastructure.adapter.out.airport.CachingAirportCatalog;
import com.twa.reservations.infrastructure.adapter.out.airport.catalog.RetryingCityCatalogClient;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Everything configurable about the airport master data: cache durations,
 * provider timeouts, retries, bulkhead, circuit and the itinerary budget.
 *
 * <p>Each default value is here and its reason is in {@code application.yml}.
 * None of them is the library default: the traffic, the cost of the call and
 * the value of the fallback are different for each dependency, and that is
 * exactly what sets the thresholds.
 */
@ConfigurationProperties(prefix = "reservations.airport-catalog")
public record AirportCatalogProperties(
        Duration cacheTtl,
        Duration negativeCacheTtl,
        Duration staleWhileError,
        Duration connectTimeout,
        Duration readTimeout,
        Duration itineraryBudget,
        RetryProperties retry,
        BulkheadProperties bulkhead,
        CircuitBreakerProperties circuitBreaker,
        String baseUrl,
        String apiKey,
        String apiKeyHeader) {

    /**
     * Default thresholds of the catalog circuit.
     *
     * <p>Window 50 / minimum 20: a typical itinerary is four cities and a
     * complex one eleven, so 20 calls are a few itineraries: enough for an
     * unlucky burst from a single request not to open the circuit, and few
     * enough to detect an outage in seconds.
     *
     * <p>Open for 5 s, which is the number that departs most from the
     * library's 60 s default: the fallback serves data that ages, so every
     * second open costs freshness, and probing is cheap (4 calls of ≤ 1 s).
     */
    private static final CircuitBreakerProperties CIRCUIT_DEFAULTS = new CircuitBreakerProperties(
            true, 50, 20, 50, Duration.ofMillis(900), 60, Duration.ofSeconds(5), 4, true, Duration.ofMinutes(10));

    public AirportCatalogProperties {
        if (cacheTtl == null) {
            cacheTtl = Duration.ofMinutes(30);
        }
        if (negativeCacheTtl == null) {
            negativeCacheTtl = Duration.ofMinutes(5);
        }
        if (staleWhileError == null) {
            staleWhileError = Duration.ofHours(2);
        }
        if (connectTimeout == null) {
            connectTimeout = Duration.ofMillis(300);
        }
        if (readTimeout == null) {
            readTimeout = Duration.ofMillis(700);
        }
        if (itineraryBudget == null || itineraryBudget.isNegative() || itineraryBudget.isZero()) {
            itineraryBudget = Duration.ofMillis(1600);
        }
        if (retry == null) {
            retry = new RetryProperties(null, null, null);
        }
        if (bulkhead == null) {
            bulkhead = new BulkheadProperties(null);
        }
        circuitBreaker = CircuitBreakerProperties.merge(circuitBreaker, CIRCUIT_DEFAULTS);
        if (apiKeyHeader == null || apiKeyHeader.isBlank()) {
            apiKeyHeader = "X-API-Key";
        }
    }

    /**
     * Retries of {@code GET /city/{code}}, the only call in the system that is
     * retried, and only because it is an idempotent read.
     */
    public record RetryProperties(Integer maxAttempts, Duration initialBackoff, Duration maxBackoff) {

        public RetryProperties {
            if (maxAttempts == null || maxAttempts < 1) {
                maxAttempts = 2;
            }
            if (initialBackoff == null) {
                initialBackoff = Duration.ofMillis(100);
            }
            if (maxBackoff == null) {
                maxBackoff = Duration.ofMillis(200);
            }
        }
    }

    /** Concurrent calls against the provider, with zero wait. */
    public record BulkheadProperties(Integer maxConcurrentCalls) {

        public BulkheadProperties {
            if (maxConcurrentCalls == null || maxConcurrentCalls < 1) {
                maxConcurrentCalls = 50;
            }
        }
    }

    public CachingAirportCatalog.Ttl cacheTtlPolicy() {
        return new CachingAirportCatalog.Ttl(cacheTtl, negativeCacheTtl, staleWhileError);
    }

    public RetryingCityCatalogClient.Retry retryPolicy() {
        return new RetryingCityCatalogClient.Retry(retry.maxAttempts(), retry.initialBackoff(), retry.maxBackoff());
    }

    /**
     * Ceiling of one attempt against the provider: the connection plus the
     * read.
     *
     * <p>It is the number the retry uses to decide whether starting another
     * attempt fits in what is left of the budget. Deriving it from the
     * timeouts instead of making it a constant is what keeps the two from
     * drifting apart: the previous javadoc declared a worst case that left out
     * the connect timeout and fell 17% short.
     */
    public Duration attemptCost() {
        return connectTimeout.plus(readTimeout);
    }

    /**
     * Worst case of resolving <strong>one</strong> city against the source,
     * with all the attempts and all the waits at their ceiling. Derived, not
     * written: a test compares it with the budget and fails the day someone
     * changes a timeout without redoing the math.
     */
    public Duration worstCasePerCity() {
        return attemptCost()
                .multipliedBy(retry.maxAttempts())
                .plus(retryPolicy().worstCaseBackoff());
    }

    /**
     * Worst case of validating a full itinerary. It is the budget, not the
     * sum: with the parallel fan-out, N cities cost the slowest one, and the
     * hard cutoff is set by the budget, which is always less than or equal to
     * the worst case of a single city.
     */
    public Duration worstCaseItinerary() {
        Duration perCity = worstCasePerCity();
        return itineraryBudget.compareTo(perCity) < 0 ? itineraryBudget : perCity;
    }

    public boolean hasRemoteCatalog() {
        return baseUrl != null && !baseUrl.isBlank();
    }

    /**
     * The API key travels in a header: without TLS it can be read on the way.
     * {@code http://} is allowed only against localhost, which is the
     * container next door on the development machine.
     */
    public boolean usesSecureTransport() {
        return !hasRemoteCatalog()
                || baseUrl.startsWith("https://")
                || baseUrl.startsWith("http://localhost")
                || baseUrl.startsWith("http://127.0.0.1");
    }

    boolean hasApiKey() {
        return apiKey != null && !apiKey.isBlank();
    }
}
