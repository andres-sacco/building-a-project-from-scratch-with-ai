package com.twa.reservations.infrastructure.cache;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Consumer;

/**
 * Decorator that publishes the metrics of a store.
 *
 * <p>A cache that nobody measures is an act of faith: there is no way to know
 * whether it helps, nor to find out the day it stops helping. A badly chosen
 * TTL, a key with more cardinality than expected or an invalidation that is
 * too aggressive all look the same from the outside, as "it is a bit slower".
 *
 * <p>The series it publishes, all with the {@code cache} tag:
 * <ul>
 *   <li>{@code reservations.cache.gets} with {@code result=hit|miss}: the hit
 *       rate, which is the metric that decides whether the cache is worth
 *       it;</li>
 *   <li>{@code reservations.cache.puts}: how much is written, to detect a key
 *       that never hits because its cardinality exploded;</li>
 *   <li>{@code reservations.cache.evictions}: explicit invalidations;</li>
 *   <li>{@code reservations.cache.errors} with {@code operation}: when the
 *       store is degrading to the source;</li>
 *   <li>{@code reservations.cache.size}: live entries, only where the store
 *       knows them (the in-memory fallback).</li>
 * </ul>
 *
 * <p>It is a decorator, and not instrumentation inside each store, for the
 * same reason the catalog cache is a decorator: the decision stays visible in
 * the wiring and each piece can be tested without the other.
 */
public final class MeteredCacheStore implements CacheStore {

    public static final String GETS = "reservations.cache.gets";
    public static final String PUTS = "reservations.cache.puts";
    public static final String EVICTIONS = "reservations.cache.evictions";
    public static final String ERRORS = "reservations.cache.errors";
    public static final String SIZE = "reservations.cache.size";

    private final CacheStore delegate;
    private final Counter hits;
    private final Counter misses;
    private final Counter puts;
    private final Counter evictions;

    public MeteredCacheStore(CacheStore delegate, String name, MeterRegistry registry) {
        this.delegate = Objects.requireNonNull(delegate, "The delegate is required");
        Objects.requireNonNull(name, "The cache name is required");
        Objects.requireNonNull(registry, "The meter registry is required");

        this.hits = Counter.builder(GETS)
                .tags(Tags.of("cache", name, "result", "hit"))
                .description("Cache reads resolved with a current value")
                .register(registry);
        this.misses = Counter.builder(GETS)
                .tags(Tags.of("cache", name, "result", "miss"))
                .description("Cache reads that had to go to the source")
                .register(registry);
        this.puts = Counter.builder(PUTS)
                .tag("cache", name)
                .description("Writes to the cache")
                .register(registry);
        this.evictions = Counter.builder(EVICTIONS)
                .tag("cache", name)
                .description("Explicit invalidations of a key")
                .register(registry);

        delegate.estimatedSize()
                .ifPresent(ignored -> registry.gauge(
                        SIZE,
                        Tags.of("cache", name),
                        delegate,
                        store -> store.estimatedSize().orElse(0L)));
    }

    /**
     * Counter of store failures, to pass to {@link RedisCacheStore}.
     *
     * <p>It is built separately from (and before) the decorator because the
     * store that fails is <em>below</em> it: if the counter lived in the
     * decorator, wiring them would be a cycle. Being a {@code Consumer} also
     * keeps {@code RedisCacheStore} free of a Micrometer dependency.
     */
    public static Consumer<String> failureMeter(String name, MeterRegistry registry) {
        return operation -> Counter.builder(ERRORS)
                .tags(Tags.of("cache", name, "operation", operation))
                .description("Operations the store could not resolve and that degraded to the source")
                .register(registry)
                .increment();
    }

    @Override
    public Optional<String> get(String key) {
        Optional<String> value = delegate.get(key);
        if (value.isPresent()) {
            hits.increment();
        } else {
            misses.increment();
        }
        return value;
    }

    @Override
    public void put(String key, String value, Duration ttl) {
        delegate.put(key, value, ttl);
        puts.increment();
    }

    @Override
    public void evict(String key) {
        delegate.evict(key);
        evictions.increment();
    }

    @Override
    public OptionalLong estimatedSize() {
        return delegate.estimatedSize();
    }
}
