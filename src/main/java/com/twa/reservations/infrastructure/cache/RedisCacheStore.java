package com.twa.reservations.infrastructure.cache;

import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * The store against Redis. Only that: it talks to Redis and
 * <strong>rethrows</strong> whatever Redis throws at it.
 *
 * <p>Before, it caught every {@code RuntimeException} and returned empty, and
 * that mixed two responsibilities in one class: <em>classifying</em> the error
 * and <em>deciding</em> what to do with it. The concrete consequence was that
 * the circuit on top could never open because of failures: Redis hard down
 * (connection refused) answers fast, so it was neither a counted failure nor a
 * slow call, and the circuit stayed {@code CLOSED} forever while 200 ms per
 * operation were still being paid. The most expensive circuit to build was
 * the least useful one.
 *
 * <p>Now the degradation to the source is applied by
 * {@link CircuitBreakingCacheStore}, which is the one that needs to see the
 * failure to count it. This class is never used on its own: it is always
 * wrapped by that decorator, and the "never fails" contract is enforced there.
 */
public final class RedisCacheStore implements CacheStore {

    private final StringRedisTemplate redis;

    public RedisCacheStore(StringRedisTemplate redis) {
        this.redis = Objects.requireNonNull(redis, "The Redis template is required");
    }

    @Override
    public Optional<String> get(String key) {
        return Optional.ofNullable(redis.opsForValue().get(key));
    }

    /**
     * A single round trip for all the keys ({@code MGET}). It is what makes
     * reading the eleven cities of an itinerary cost one timeout and not
     * eleven.
     */
    @Override
    public Map<String, String> getAll(Collection<String> keys) {
        if (keys.isEmpty()) {
            return Map.of();
        }
        List<String> ordered = List.copyOf(keys);
        List<String> values = redis.opsForValue().multiGet(ordered);
        Map<String, String> found = new LinkedHashMap<>();
        if (values == null) {
            return found;
        }
        for (int i = 0; i < ordered.size() && i < values.size(); i++) {
            String value = values.get(i);
            if (value != null) {
                found.put(ordered.get(i), value);
            }
        }
        return found;
    }

    @Override
    public void put(String key, String value, Duration ttl) {
        if (ttl == null || ttl.isNegative() || ttl.isZero()) {
            return;
        }
        redis.opsForValue().set(key, value, ttl);
    }

    @Override
    public void evict(String key) {
        redis.delete(key);
    }
}
