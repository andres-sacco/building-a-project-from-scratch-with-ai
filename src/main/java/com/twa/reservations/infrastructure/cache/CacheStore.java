package com.twa.reservations.infrastructure.cache;

import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Key/value store with expiration.
 *
 * <p>It is the only point of the system that knows <em>where</em> the cache
 * lives. The decorators that cache something (the airport master data, the
 * total of the listing, the version of a reservation) depend on this interface
 * and not on Redis, so the same code runs with the distributed store, with the
 * in-memory fallback or, in a test, with one that always fails.
 *
 * <p>It lives in {@code infrastructure} on purpose: the domain and the
 * application do not know it, and {@code HexagonalArchitectureTest} checks it.
 * A cache is a deployment decision, not a business rule.
 *
 * <h2>The important contract: it never fails, and where it is enforced</h2>
 * Toward its users, a {@code CacheStore} does not propagate infrastructure
 * errors: if the store does not respond, {@link #get(String)} returns
 * {@link Optional#empty()} (the same as a miss) and {@link #put} and
 * {@link #evict} do nothing. A Redis that is down degrades the system to going
 * to the source, which is exactly how it worked before the cache existed.
 *
 * <p>What changed in this step is <strong>who</strong> enforces that
 * contract. Before, {@code RedisCacheStore} enforced it: it caught every
 * {@code RuntimeException} and returned empty. The side effect was that the
 * circuit on top saw 100% of the calls as successful: with Redis hard down
 * (it answers <em>fast</em>, neither a failure nor a slow call) the circuit
 * could never open and the round trip was still paid on every operation. The
 * Redis store now <strong>rethrows</strong>, and the degradation is decided by
 * {@link CircuitBreakingCacheStore}, which is the one that needs to see the
 * failure to count it.
 *
 * <h2>Why {@code String} and not a generic type</h2>
 * What is cached here are scalars: a boolean, a total, a version number.
 * Serializing them is trivial, and doing it explicitly in each decorator keeps
 * the store free of Jackson dependencies and of the temptation to store a
 * whole object, which is exactly what the sensitive-data restriction forbids.
 */
public interface CacheStore {

    /**
     * Current value of the key.
     *
     * @return the value, or empty if it is not there, expired or the store did
     *     not respond
     */
    Optional<String> get(String key);

    /**
     * Stores the value with the given expiration.
     *
     * <p>A store failure is swallowed: not storing is a future miss, not an
     * error of the request in progress.
     */
    void put(String key, String value, Duration ttl);

    /** Deletes the key. It is idempotent: deleting something that is not there is not an error. */
    void evict(String key);

    /**
     * Reads several keys at once. Returns only the ones that had a value.
     *
     * <p>It exists because of the latency budget, not for elegance: an
     * itinerary of eleven cities is eleven reads, and with a slow cache that is
     * eleven times the timeout <em>in series</em> before validation even
     * starts. Grouped, it is a single wait. The default implementation is the
     * loop (which is right for an in-memory store) and Redis replaces it with
     * an {@code MGET}.
     */
    default Map<String, String> getAll(Collection<String> keys) {
        Map<String, String> values = new LinkedHashMap<>();
        for (String key : keys) {
            get(key).ifPresent(value -> values.put(key, value));
        }
        return values;
    }

    /**
     * Number of entries, if the store knows it.
     *
     * <p>The in-memory fallback knows it and it is published as a metric.
     * Redis does not: asking a shared database for its size is a
     * {@code DBSIZE} that counts keys from every use, so it returns empty
     * instead of publishing a number that means something else.
     */
    default OptionalLong estimatedSize() {
        return OptionalLong.empty();
    }
}
