package com.twa.reservations.infrastructure.cache;

import java.time.Duration;
import java.util.Optional;

/**
 * Store that never keeps anything, as if the cache were down.
 *
 * <p>It is the double that checks the most important constraint of the design:
 * a cache outage cannot take the service down or change what the client sees.
 * It honors the {@link CacheStore} contract (it does not propagate errors,
 * everything is a miss), which is exactly what {@code RedisCacheStore} degrades
 * to when Redis does not answer.
 */
public final class FailingCacheStore implements CacheStore {

    private int gets;
    private int puts;

    @Override
    public Optional<String> get(String key) {
        gets++;
        return Optional.empty();
    }

    @Override
    public void put(String key, String value, Duration ttl) {
        puts++;
    }

    @Override
    public void evict(String key) {
        // Nothing to delete: it was never stored.
    }

    public int gets() {
        return gets;
    }

    public int puts() {
        return puts;
    }
}
