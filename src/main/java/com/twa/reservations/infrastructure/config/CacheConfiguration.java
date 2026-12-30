package com.twa.reservations.infrastructure.config;

import com.twa.reservations.infrastructure.adapter.in.rest.ReservationVersionCache;
import com.twa.reservations.infrastructure.adapter.out.persistence.CachingReservationSearchQuery;
import com.twa.reservations.infrastructure.adapter.out.persistence.ReservationSearchJpaQuery;
import com.twa.reservations.infrastructure.adapter.out.persistence.ReservationSearchQuery;
import com.twa.reservations.infrastructure.cache.CacheKeys;
import com.twa.reservations.infrastructure.cache.CacheStore;
import com.twa.reservations.infrastructure.cache.CircuitBreakingCacheStore;
import com.twa.reservations.infrastructure.cache.InMemoryCacheStore;
import com.twa.reservations.infrastructure.cache.MeteredCacheStore;
import com.twa.reservations.infrastructure.cache.RedisCacheStore;
import com.twa.reservations.infrastructure.resilience.Circuit;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Wiring of the cache: where it lives and who uses it.
 *
 * <p>It is in a separate file from {@link AdapterConfiguration} because it
 * describes a different decision: that one composes the outbound adapters,
 * this one says what is cached. The two decisions read better apart, and this
 * is the one that will change when a new bottleneck shows up.
 *
 * <h2>One store per use, not a shared one</h2>
 * The three caches have their own {@link CacheStore}. It is not for isolation
 * (the keys are already prefixed and do not collide) but for observability:
 * with one store per use, the metrics come out tagged and you can see that the
 * catalog hits 99% while the listing total hits 40%. With a single store, the
 * two series add up and neither can be diagnosed.
 *
 * <h2>Redis or memory, by configuration</h2>
 * The switch is {@code reservations.cache.redis.enabled}. Off, each use gets
 * a bounded {@link InMemoryCacheStore}: the application starts and the tests
 * run without Redis, which is an explicit constraint of the design. On, the
 * same code starts sharing the cache across instances without any decorator
 * or use case noticing.
 *
 * <p>The {@link StringRedisTemplate} is requested through an
 * {@link ObjectProvider}: if someone turns on the switch in a context where
 * Spring did not autoconfigure Redis, the problem is logged and it falls back,
 * instead of breaking startup because of a cache.
 */
@Configuration
@EnableConfigurationProperties(CacheProperties.class)
public class CacheConfiguration {

    private static final Logger log = LoggerFactory.getLogger(CacheConfiguration.class);

    /** Names of the caches: they are the {@code cache} tag of the metrics. */
    public static final String CITY_CATALOG_CACHE = "city-catalog";

    public static final String RESERVATION_COUNT_CACHE = "reservation-count";
    public static final String RESERVATION_VERSION_CACHE = "reservation-version";

    /** Store of the city master data (P0). */
    @Bean
    public CacheStore cityCatalogCacheStore(
            CacheProperties properties,
            ObjectProvider<StringRedisTemplate> redis,
            MeterRegistry registry,
            Circuit redisCircuit,
            Clock clock) {
        // The only cache with a warm local fallback, and only for the
        // 'catalog:city:' prefix. See CircuitBreakingCacheStore: the version
        // keys can NOT fall back to memory because they are invalidated
        // actively, and a per-instance copy would give inconsistent ETags.
        InMemoryCacheStore cityFallback = new InMemoryCacheStore(clock, properties.cityFallbackMaxEntries());
        return cacheStore(
                CITY_CATALOG_CACHE,
                properties,
                redis,
                registry,
                redisCircuit,
                clock,
                cityFallback,
                CacheKeys.CITY_PREFIX);
    }

    /** Store of the listing total (P1). */
    @Bean
    public CacheStore reservationCountCacheStore(
            CacheProperties properties,
            ObjectProvider<StringRedisTemplate> redis,
            MeterRegistry registry,
            Circuit redisCircuit,
            Clock clock) {
        return cacheStore(RESERVATION_COUNT_CACHE, properties, redis, registry, redisCircuit, clock, null, null);
    }

    /** Store of the version of a reservation (P2). */
    @Bean
    public CacheStore reservationVersionCacheStore(
            CacheProperties properties,
            ObjectProvider<StringRedisTemplate> redis,
            MeterRegistry registry,
            Circuit redisCircuit,
            Clock clock) {
        return cacheStore(RESERVATION_VERSION_CACHE, properties, redis, registry, redisCircuit, clock, null, null);
    }

    /**
     * Decorator of the listing, declared {@code @Primary} because
     * {@link ReservationSearchJpaQuery} is also a candidate for
     * {@link ReservationSearchQuery}: the adapter has to receive the caching
     * one, and the database one stays reachable through its concrete type.
     */
    @Bean
    @Primary
    public ReservationSearchQuery cachingReservationSearchQuery(
            ReservationSearchJpaQuery delegate, CacheStore reservationCountCacheStore, CacheProperties properties) {
        return new CachingReservationSearchQuery(
                delegate, reservationCountCacheStore, properties.reservationCountTtl());
    }

    /** Version cache that the REST adapter uses to answer {@code 304}. */
    @Bean
    public ReservationVersionCache reservationVersionCache(
            CacheStore reservationVersionCacheStore, CacheProperties properties) {
        return new ReservationVersionCache(reservationVersionCacheStore, properties.reservationVersionTtl());
    }

    /**
     * The order of the cache decorators, and why:
     *
     * <pre>
     * MeteredCacheStore              the metrics are still visible with the circuit open
     * └── CircuitBreakingCacheStore  circuit + degradation + L1 by prefix
     *     └── RedisCacheStore        talks to Redis and rethrows
     * </pre>
     *
     * <p>The meter stays <strong>outside</strong> the circuit on purpose:
     * inside, with the circuit open we would stop publishing
     * {@code reservations.cache.gets} and the panel would show silence instead
     * of degradation, which is the difference between "nothing is happening"
     * and "we are not finding out".
     */
    private static CacheStore cacheStore(
            String name,
            CacheProperties properties,
            ObjectProvider<StringRedisTemplate> redis,
            MeterRegistry registry,
            Circuit redisCircuit,
            Clock clock,
            CacheStore localFallback,
            String localPrefix) {
        Consumer<String> failures = MeteredCacheStore.failureMeter(name, registry);
        CacheStore store = backingStore(name, properties, redis, clock);
        if (store instanceof RedisCacheStore) {
            store = new CircuitBreakingCacheStore(store, redisCircuit, failures, localFallback, localPrefix);
        }
        return new MeteredCacheStore(store, name, registry);
    }

    private static CacheStore backingStore(
            String name, CacheProperties properties, ObjectProvider<StringRedisTemplate> redis, Clock clock) {
        if (!properties.redis().enabled()) {
            log.info(
                    "Cache '{}': in memory, up to {} entries " + "(no 'reservations.cache.redis.enabled')",
                    name,
                    properties.maxEntries());
            return new InMemoryCacheStore(clock, properties.maxEntries());
        }

        StringRedisTemplate template = redis.getIfAvailable();
        if (template == null) {
            log.warn(
                    "Cache '{}': Redis was requested but there is no StringRedisTemplate in the context; "
                            + "using the in-memory cache",
                    name);
            return new InMemoryCacheStore(clock, properties.maxEntries());
        }

        log.info("Cache '{}': Redis, with circuit", name);
        return new RedisCacheStore(template);
    }
}
