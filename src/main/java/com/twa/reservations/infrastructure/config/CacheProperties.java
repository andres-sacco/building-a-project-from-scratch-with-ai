package com.twa.reservations.infrastructure.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Cache parameters.
 *
 * <p>The Redis connection is not configured here: it uses the standard
 * {@code spring.data.redis.*} properties. The only setting of our own is the
 * {@code redis.enabled} switch, which decides whether the store is the
 * distributed one or the in-memory fallback. Off, the application starts and
 * the tests run without Redis, just as they start without the external
 * catalog.
 *
 * <h2>The TTLs, one by one</h2>
 * None is chosen out of habit; each one comes from what happens if the value
 * goes stale:
 *
 * <ul>
 *   <li>{@code reservation-count-ttl} (45 s): the total of a pagination is a
 *       hint for the UI, not an invariant. Saying 1,204 when there are 1,205
 *       for half a minute breaks nothing, and a short TTL makes any active
 *       invalidation unnecessary, which would also be impossible: there is
 *       no way to know which filters a new reservation matches without
 *       scanning the keys.</li>
 *   <li>{@code reservation-version-ttl} (60 s): here there is active
 *       invalidation on every write, and the TTL is the safety net for when
 *       it is lost (process down between the commit and the delete, or Redis
 *       not responding). One minute bounds the damage; without a TTL, a lost
 *       invalidation would be permanent.</li>
 * </ul>
 *
 * <h2>The memory bound</h2>
 * {@code max-entries} bounds the in-memory fallback, which is the only store
 * without an eviction policy of its own. Against Redis the bound is set by the
 * provider: on a free tier it has to be left at {@code allkeys-lru}, which with
 * these TTLs and these sizes (tens of KB for the catalog, hundreds of KB for
 * the totals, ~90 B per hot reservation) should never kick in.
 *
 * @param maxEntries            maximum entries of the in-memory store
 * @param reservationCountTtl   validity of the listing total
 * @param reservationVersionTtl validity of the version of a reservation
 * @param redis                 configuration of the distributed store
 */
@ConfigurationProperties(prefix = "reservations.cache")
public record CacheProperties(
        Integer maxEntries,
        Integer cityFallbackMaxEntries,
        Duration reservationCountTtl,
        Duration reservationVersionTtl,
        Redis redis,
        CircuitBreakerProperties circuitBreaker) {

    /**
     * Default thresholds of the Redis circuit.
     *
     * <p>Window 100 / minimum 30: it is the dependency with the most calls
     * per request, so 30 calls are a couple of requests and the window of 100
     * still represents a few seconds of traffic.
     *
     * <p>Slow call at 150 ms against a 200 ms timeout: a healthy Redis read on
     * the same network takes single-digit milliseconds, so 150 ms is already
     * the zone where the cache stopped being a shortcut.
     *
     * <p>Open for 10 s: a Redis failover or a container restart takes on the
     * order of 5 to 15 s. Less would mean probing against something that has
     * not come back yet, and each probing round costs five timeouts.
     */
    private static final CircuitBreakerProperties CIRCUIT_DEFAULTS = new CircuitBreakerProperties(
            true, 100, 30, 50, Duration.ofMillis(150), 60, Duration.ofSeconds(10), 5, true, Duration.ofMinutes(10));

    public CacheProperties {
        if (maxEntries == null || maxEntries <= 0) {
            maxEntries = 50_000;
        }
        if (cityFallbackMaxEntries == null || cityFallbackMaxEntries <= 0) {
            cityFallbackMaxEntries = 10_000;
        }
        if (reservationCountTtl == null) {
            reservationCountTtl = Duration.ofSeconds(45);
        }
        if (reservationVersionTtl == null) {
            reservationVersionTtl = Duration.ofSeconds(60);
        }
        if (redis == null) {
            redis = new Redis(false);
        }
        circuitBreaker = CircuitBreakerProperties.merge(circuitBreaker, CIRCUIT_DEFAULTS);
    }

    /** @param enabled {@code true} to use Redis; {@code false} keeps the cache in memory */
    public record Redis(boolean enabled) {}
}
