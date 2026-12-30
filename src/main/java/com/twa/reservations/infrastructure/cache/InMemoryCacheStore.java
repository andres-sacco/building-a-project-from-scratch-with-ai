package com.twa.reservations.infrastructure.cache;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * In-process memory store. It is the fallback when there is no Redis.
 *
 * <p>It exists because of an explicit constraint: the application has to start
 * and the tests have to run without Redis available. With this store, the
 * cache keeps working (local to the process, like the
 * {@code ConcurrentHashMap} that {@code CachingAirportCatalog} had before) and
 * enabling Redis is a configuration change, not a code change.
 *
 * <p>Its limit is known and has to be kept in mind: with N instances there are
 * N cold caches. Every deploy and every horizontal scale-out triggers a
 * stampede against the source right when the system is most fragile. That is
 * why the target for the production environment is Redis and this is plan B.
 *
 * <h2>Memory bound</h2>
 * The map is bounded by {@code maxEntries}. When it reaches the limit, expired
 * entries are purged first and, if that is not enough, the ones closest to
 * expiring are evicted. Without that bound, a buggy client that queries random
 * codes would make the map grow until {@code OutOfMemoryError}: the cache
 * would stop being an optimization and become a failure.
 */
public final class InMemoryCacheStore implements CacheStore {

    /** Fraction of the map evicted at once, so as not to evict on every write. */
    private static final double EVICTION_RATIO = 0.1;

    private final Clock clock;
    private final int maxEntries;
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();
    private final AtomicLong capacityEvictions = new AtomicLong();

    public InMemoryCacheStore(Clock clock, int maxEntries) {
        this.clock = Objects.requireNonNull(clock, "The clock is required");
        if (maxEntries <= 0) {
            throw new IllegalArgumentException("The maximum number of entries must be positive");
        }
        this.maxEntries = maxEntries;
    }

    @Override
    public Optional<String> get(String key) {
        Entry entry = entries.get(key);
        if (entry == null) {
            return Optional.empty();
        }
        if (entry.isExpiredAt(clock.instant())) {
            // It is deleted on read: without this, a key that nobody asks for
            // again would take up space until capacity eviction reaches it.
            entries.remove(key, entry);
            return Optional.empty();
        }
        return Optional.of(entry.value());
    }

    @Override
    public void put(String key, String value, Duration ttl) {
        Objects.requireNonNull(key, "The key is required");
        Objects.requireNonNull(value, "The value is required");
        if (ttl == null || ttl.isNegative() || ttl.isZero()) {
            return;
        }
        if (entries.size() >= maxEntries && !entries.containsKey(key)) {
            makeRoom();
        }
        entries.put(key, new Entry(value, clock.instant().plus(ttl)));
    }

    @Override
    public void evict(String key) {
        entries.remove(key);
    }

    @Override
    public OptionalLong estimatedSize() {
        return OptionalLong.of(entries.size());
    }

    /** Number of entries evicted for lack of space, not because they expired. */
    public long capacityEvictions() {
        return capacityEvictions.get();
    }

    /**
     * Frees space: first what expired, then what is about to expire.
     *
     * <p>It is not an LRU. Evicting by closest expiration is cheaper (there is
     * no need to record accesses) and it is enough here: what is stored are
     * scalars with a short TTL, so the oldest entry is almost always the least
     * useful one. If the limit were reached often, the right answer is to
     * enable Redis, not to tune the eviction policy of a plan B.
     */
    private void makeRoom() {
        Instant now = clock.instant();
        int before = entries.size();
        entries.entrySet().removeIf(entry -> entry.getValue().isExpiredAt(now));
        capacityEvictions.addAndGet(before - entries.size());

        if (entries.size() < maxEntries) {
            return;
        }

        int toEvict = Math.max(1, (int) (maxEntries * EVICTION_RATIO));
        List<String> oldest = entries.entrySet().stream()
                .sorted(Comparator.comparing(entry -> entry.getValue().expiresAt()))
                .limit(toEvict)
                .map(Map.Entry::getKey)
                .toList();
        oldest.forEach(entries::remove);
        capacityEvictions.addAndGet(oldest.size());
    }

    private record Entry(String value, Instant expiresAt) {

        boolean isExpiredAt(Instant now) {
            return !now.isBefore(expiresAt);
        }
    }
}
