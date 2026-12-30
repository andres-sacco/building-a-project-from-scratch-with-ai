package com.twa.reservations.infrastructure.adapter.in.rest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.twa.reservations.domain.model.ReservationId;
import com.twa.reservations.infrastructure.cache.CacheKeys;
import com.twa.reservations.infrastructure.cache.FailingCacheStore;
import com.twa.reservations.infrastructure.cache.InMemoryCacheStore;
import com.twa.reservations.support.MutableClock;
import com.twa.reservations.support.TestFixtures;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("ReservationVersionCache")
class ReservationVersionCacheTest {

    private static final Duration TTL = Duration.ofSeconds(60);
    private static final ReservationId ID = ReservationId.of(1042L);

    private MutableClock clock;
    private InMemoryCacheStore store;
    private ReservationVersionCache cache;

    @BeforeEach
    void setUp() {
        clock = MutableClock.at(TestFixtures.NOW);
        store = new InMemoryCacheStore(clock, 1_000);
        cache = new ReservationVersionCache(store, TTL);
    }

    @Test
    @DisplayName("returns the remembered version")
    void remembersVersion() {
        cache.remember(ID, 7L);

        assertThat(cache.find(ID)).hasValue(7L);
    }

    @Test
    @DisplayName("a reservation that was never read is a miss")
    void missesUnknownReservation() {
        assertThat(cache.find(ID)).isEmpty();
    }

    @Test
    @DisplayName("each reservation has its own key")
    void separatesReservations() {
        cache.remember(ID, 7L);
        cache.remember(ReservationId.of(9L), 2L);

        assertThat(cache.find(ID)).hasValue(7L);
        assertThat(cache.find(ReservationId.of(9L))).hasValue(2L);
    }

    @Test
    @DisplayName("forget deletes the key: it is what every write does after the commit")
    void forgetRemovesTheKey() {
        cache.remember(ID, 7L);

        cache.forget(ID);

        assertThat(store.get(CacheKeys.RESERVATION_VERSION_PREFIX + "1042")).isEmpty();
        assertThat(cache.find(ID)).isEmpty();
    }

    @Test
    @DisplayName("the TTL is the safety net if an invalidation is lost")
    void expiresAfterTtl() {
        cache.remember(ID, 7L);

        clock.advance(TTL.minusSeconds(1));
        assertThat(cache.find(ID)).hasValue(7L);

        clock.advance(Duration.ofSeconds(1));
        assertThat(cache.find(ID))
                .as("a lost invalidation stops doing damage when the TTL expires")
                .isEmpty();
    }

    @Test
    @DisplayName("what is stored is an integer: there is nothing sensitive to protect")
    void storesOnlyTheVersion() {
        cache.remember(ID, 7L);

        assertThat(store.get(CacheKeys.RESERVATION_VERSION_PREFIX + "1042")).contains("7");
    }

    @Test
    @DisplayName("an unreadable value is a miss")
    void treatsCorruptValueAsMiss() {
        store.put(CacheKeys.RESERVATION_VERSION_PREFIX + "1042", "seven", TTL);

        assertThat(cache.find(ID)).isEmpty();
    }

    @Test
    @DisplayName("with the cache down everything is a miss and nobody notices")
    void degradesWhenTheCacheIsDown() {
        ReservationVersionCache degraded = new ReservationVersionCache(new FailingCacheStore(), TTL);

        degraded.remember(ID, 7L);
        degraded.forget(ID);

        assertThat(degraded.find(ID)).isEmpty();
    }

    @Test
    @DisplayName("requires a store and a positive TTL")
    void validatesConstructorArguments() {
        assertThatThrownBy(() -> new ReservationVersionCache(null, TTL)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ReservationVersionCache(store, null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ReservationVersionCache(store, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
