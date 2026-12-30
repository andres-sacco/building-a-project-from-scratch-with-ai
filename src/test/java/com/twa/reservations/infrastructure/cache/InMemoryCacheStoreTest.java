package com.twa.reservations.infrastructure.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.twa.reservations.support.MutableClock;
import com.twa.reservations.support.TestFixtures;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("InMemoryCacheStore")
class InMemoryCacheStoreTest {

    private static final Duration TTL = Duration.ofMinutes(1);

    private MutableClock clock;
    private InMemoryCacheStore store;

    @BeforeEach
    void setUp() {
        clock = MutableClock.at(TestFixtures.NOW);
        store = new InMemoryCacheStore(clock, 100);
    }

    @Test
    @DisplayName("returns what it stored")
    void storesAndReads() {
        store.put("k", "v", TTL);

        assertThat(store.get("k")).contains("v");
    }

    @Test
    @DisplayName("a key that was never stored is a miss")
    void missesUnknownKey() {
        assertThat(store.get("k")).isEmpty();
    }

    @Test
    @DisplayName("the entry stops being served when the TTL expires")
    void expiresAfterTtl() {
        store.put("k", "v", TTL);

        clock.advance(TTL.minusSeconds(1));
        assertThat(store.get("k")).contains("v");

        clock.advance(Duration.ofSeconds(1));
        assertThat(store.get("k")).isEmpty();
    }

    @Test
    @DisplayName("reading an expired entry removes it from the map")
    void releasesMemoryOnExpiredRead() {
        store.put("k", "v", TTL);
        clock.advance(TTL);

        store.get("k");

        assertThat(store.estimatedSize()).hasValue(0L);
    }

    @Test
    @DisplayName("evict deletes the key")
    void evictsKey() {
        store.put("k", "v", TTL);

        store.evict("k");

        assertThat(store.get("k")).isEmpty();
    }

    @Test
    @DisplayName("deleting something that is not there is not an error")
    void evictIsIdempotent() {
        store.evict("does-not-exist");

        assertThat(store.get("does-not-exist")).isEmpty();
    }

    @Test
    @DisplayName("it does not grow past the cap: a buggy client cannot exhaust the memory")
    void boundsItsSize() {
        InMemoryCacheStore bounded = new InMemoryCacheStore(clock, 10);

        for (int i = 0; i < 1_000; i++) {
            bounded.put("k" + i, "v", TTL);
        }

        assertThat(bounded.estimatedSize().orElseThrow()).isLessThanOrEqualTo(10L);
        assertThat(bounded.capacityEvictions()).isPositive();
    }

    @Test
    @DisplayName("when evicting it prefers expired entries over live ones")
    void prefersEvictingExpiredEntries() {
        InMemoryCacheStore bounded = new InMemoryCacheStore(clock, 4);
        bounded.put("old", "v", Duration.ofSeconds(1));
        clock.advance(Duration.ofSeconds(2));
        bounded.put("new-1", "v", TTL);
        bounded.put("new-2", "v", TTL);
        bounded.put("new-3", "v", TTL);

        // The fourth entry forces it to make room: the expired one is the one to go.
        bounded.put("new-4", "v", TTL);

        assertThat(bounded.get("new-1")).contains("v");
        assertThat(bounded.get("new-4")).contains("v");
        assertThat(bounded.get("old")).isEmpty();
    }

    @Test
    @DisplayName("a non-positive TTL stores nothing, instead of storing forever")
    void ignoresNonPositiveTtl() {
        store.put("k", "v", Duration.ZERO);
        store.put("k2", "v", Duration.ofSeconds(-1));
        store.put("k3", "v", null);

        assertThat(store.get("k")).isEmpty();
        assertThat(store.get("k2")).isEmpty();
        assertThat(store.get("k3")).isEmpty();
    }

    @Test
    @DisplayName("requires a clock and a positive cap")
    void validatesConstructorArguments() {
        assertThatThrownBy(() -> new InMemoryCacheStore(null, 10)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new InMemoryCacheStore(clock, 0)).isInstanceOf(IllegalArgumentException.class);
    }
}
