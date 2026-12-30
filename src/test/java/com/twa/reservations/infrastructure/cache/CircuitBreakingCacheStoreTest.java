package com.twa.reservations.infrastructure.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.twa.reservations.infrastructure.config.CircuitBreakerProperties;
import com.twa.reservations.infrastructure.resilience.Circuit;
import com.twa.reservations.infrastructure.resilience.Failures;
import com.twa.reservations.support.MutableClock;
import com.twa.reservations.support.TestFixtures;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;

/**
 * The decorator that gives the cache back its "never fails" contract and, along
 * the way, lets the Redis circuit open.
 */
@DisplayName("CircuitBreakingCacheStore")
class CircuitBreakingCacheStoreTest {

    private static final Duration TTL = Duration.ofMinutes(5);
    private static final String CITY_KEY = CacheKeys.CITY_PREFIX + "EZE";
    private static final String VERSION_KEY = CacheKeys.RESERVATION_VERSION_PREFIX + "42";

    private MutableClock clock;
    private BrokenRedis redis;
    private InMemoryCacheStore local;
    private List<String> failures;

    @BeforeEach
    void setUp() {
        clock = MutableClock.at(TestFixtures.NOW);
        redis = new BrokenRedis();
        local = new InMemoryCacheStore(clock, 100);
        failures = new ArrayList<>();
    }

    @Test
    @DisplayName("finding 2: a hard Redis outage DOES count for the circuit, and opens it")
    void aHardRedisOutageOpensTheCircuit() {
        // This was the finding: with the store swallowing the errors, a hard
        // Redis outage (connection refused, which answers fast) was neither a
        // counted failure nor a slow call, so the circuit stayed closed
        // forever and every operation kept paying for the round trip. The
        // most expensive circuit to build was the least useful one.
        Circuit circuit = circuit("redis-opens", 10, 5, 50);
        CacheStore store = new CircuitBreakingCacheStore(redis, circuit, failures::add, null, null);
        redis.broken(true);

        for (int i = 0; i < 5; i++) {
            assertThat(store.get("k")).isEmpty();
        }

        assertThat(circuit.state()).isEqualTo(CircuitBreaker.State.OPEN);
        assertThat(failures).hasSize(5).containsOnly("get");
    }

    @Test
    @DisplayName("a Redis error is never propagated: the request goes on against the origin")
    void neverPropagatesACacheFailure() {
        Circuit circuit = circuit("redis-degrades", 100, 50, 50);
        CacheStore store = new CircuitBreakingCacheStore(redis, circuit, failures::add, null, null);
        redis.broken(true);

        assertThat(store.get("k")).isEmpty();
        assertThatCode(() -> store.put("k", "v", TTL)).doesNotThrowAnyException();
        assertThatCode(() -> store.evict("k")).doesNotThrowAnyException();
        assertThat(failures).containsExactly("get", "put", "evict");
    }

    @Test
    @DisplayName("with the circuit open, operations cost nothing: they never reach Redis")
    void anOpenCircuitSkipsRedisEntirely() {
        Circuit circuit = circuit("redis-short-circuits", 10, 5, 50);
        CacheStore store = new CircuitBreakingCacheStore(redis, circuit, failures::add, null, null);
        redis.broken(true);

        for (int i = 0; i < 5; i++) {
            store.get("k");
        }
        int afterOpening = redis.calls();

        for (int i = 0; i < 20; i++) {
            store.get("k");
            store.put("k", "v", TTL);
        }

        assertThat(redis.calls()).isEqualTo(afterOpening);
    }

    @Test
    @DisplayName("finding 3: the city L1 is ALWAYS written, so it is warm when Redis goes down")
    void theCityFallbackIsWrittenThrough() {
        // If the L1 were only filled once Redis goes down, it would start empty
        // exactly when it is needed: the first request for each city (the one
        // that matters) would find nothing, and a Redis outage would take down
        // the catalog's stale-while-error, which is the only defense of the
        // request path.
        Circuit circuit = circuit("redis-l1", 10, 5, 50);
        CacheStore store = new CircuitBreakingCacheStore(redis, circuit, failures::add, local, CacheKeys.CITY_PREFIX);

        store.put(CITY_KEY, "true@999", TTL);
        assertThat(local.get(CITY_KEY))
                .as("written to memory even though Redis was perfectly healthy")
                .contains("true@999");

        redis.broken(true);
        assertThat(store.get(CITY_KEY))
                .as("and with Redis down it is served from there: stale-while-error survives")
                .contains("true@999");
    }

    @Test
    @DisplayName("version keys NEVER fall back to memory: an inconsistent ETag is worse than a miss")
    void versionKeysNeverFallBackToMemory() {
        // rsv:ver:* is actively invalidated on every write, and a per-instance
        // copy does not receive that invalidation. With N instances, an ETag
        // served from A's memory after B modified the reservation produces a
        // 412 on a correct If-Match (or worse, a 304 on a resource that
        // changed). A degraded cache can be slow; it cannot be inconsistent.
        Circuit circuit = circuit("redis-version", 10, 5, 50);
        CacheStore store = new CircuitBreakingCacheStore(redis, circuit, failures::add, local, CacheKeys.CITY_PREFIX);

        store.put(VERSION_KEY, "7", TTL);
        assertThat(local.get(VERSION_KEY)).isEmpty();

        redis.broken(true);
        assertThat(store.get(VERSION_KEY))
                .as("for these keys, degrading means a miss, which is always correct")
                .isEmpty();
    }

    @Test
    @DisplayName("getAll degrades to the L1 for cities and to empty for the rest")
    void bulkReadFallsBackByPrefix() {
        Circuit circuit = circuit("redis-bulk", 10, 5, 50);
        CacheStore store = new CircuitBreakingCacheStore(redis, circuit, failures::add, local, CacheKeys.CITY_PREFIX);
        store.put(CITY_KEY, "true@999", TTL);
        store.put(VERSION_KEY, "7", TTL);

        redis.broken(true);

        assertThat(store.getAll(List.of(CITY_KEY, VERSION_KEY))).containsExactly(Map.entry(CITY_KEY, "true@999"));
    }

    private static Circuit circuit(String name, int window, int minimum, int failureRate) {
        CircuitBreakerProperties properties = new CircuitBreakerProperties(
                true,
                window,
                minimum,
                failureRate,
                Duration.ofSeconds(10),
                100,
                Duration.ofSeconds(30),
                2,
                true,
                Duration.ofHours(1));
        return Circuit.of(
                name,
                properties,
                Failures::cache,
                CircuitBreakerRegistry.ofDefaults(),
                MutableClock.at(TestFixtures.NOW));
    }

    /** A Redis that can be broken and fixed at will, and that counts accesses. */
    private static final class BrokenRedis implements CacheStore {

        private final AtomicBoolean broken = new AtomicBoolean();
        private final AtomicInteger calls = new AtomicInteger();
        private final java.util.Map<String, String> values = new java.util.LinkedHashMap<>();

        void broken(boolean value) {
            broken.set(value);
        }

        int calls() {
            return calls.get();
        }

        private void touch() {
            calls.incrementAndGet();
            if (broken.get()) {
                throw new RedisConnectionFailureException("Redis down");
            }
        }

        @Override
        public Optional<String> get(String key) {
            touch();
            return Optional.ofNullable(values.get(key));
        }

        @Override
        public Map<String, String> getAll(Collection<String> keys) {
            touch();
            Map<String, String> found = new java.util.LinkedHashMap<>();
            keys.forEach(key -> {
                String value = values.get(key);
                if (value != null) {
                    found.put(key, value);
                }
            });
            return found;
        }

        @Override
        public void put(String key, String value, Duration ttl) {
            touch();
            values.put(key, value);
        }

        @Override
        public void evict(String key) {
            touch();
            values.remove(key);
        }
    }
}
