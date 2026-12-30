package com.twa.reservations.infrastructure.adapter.out.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.twa.reservations.application.query.ReservationSearchCriteria;
import com.twa.reservations.application.query.ReservationSortBy;
import com.twa.reservations.application.query.SortDirection;
import com.twa.reservations.domain.model.Email;
import com.twa.reservations.domain.model.ReservationStatus;
import com.twa.reservations.infrastructure.cache.CacheKeys;
import com.twa.reservations.infrastructure.cache.FailingCacheStore;
import com.twa.reservations.infrastructure.cache.InMemoryCacheStore;
import com.twa.reservations.support.MutableClock;
import com.twa.reservations.support.TestFixtures;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("CachingReservationSearchQuery")
class CachingReservationSearchQueryTest {

    private static final Duration TTL = Duration.ofSeconds(45);

    @Mock
    private ReservationSearchQuery delegate;

    private MutableClock clock;
    private InMemoryCacheStore store;
    private CachingReservationSearchQuery query;

    @BeforeEach
    void setUp() {
        clock = MutableClock.at(TestFixtures.NOW);
        store = new InMemoryCacheStore(clock, 1_000);
        query = new CachingReservationSearchQuery(delegate, store, TTL);
    }

    private static ReservationSearchCriteria criteria(int page, int size, ReservationSortBy sortBy) {
        return new ReservationSearchCriteria(
                Optional.empty(), Set.of(), Optional.empty(), Optional.empty(), page, size, sortBy, SortDirection.DESC);
    }

    @Test
    @DisplayName("the second count with the same filter does not go back to the database")
    void cachesTheCount() {
        ReservationSearchCriteria criteria = ReservationSearchCriteria.unfiltered();
        when(delegate.count(criteria)).thenReturn(1_204L);

        assertThat(query.count(criteria)).isEqualTo(1_204L);
        assertThat(query.count(criteria)).isEqualTo(1_204L);

        verify(delegate, times(1)).count(criteria);
    }

    @Test
    @DisplayName("the key ignores page, size and sort: the pages of the same filter share one entry")
    void sharesOneEntryAcrossPages() {
        when(delegate.count(org.mockito.ArgumentMatchers.any())).thenReturn(1_204L);

        assertThat(query.count(criteria(0, 20, ReservationSortBy.CREATED_AT))).isEqualTo(1_204L);
        assertThat(query.count(criteria(3, 50, ReservationSortBy.FIRST_DEPARTURE_AT)))
                .isEqualTo(1_204L);

        verify(delegate, times(1)).count(org.mockito.ArgumentMatchers.any());
        assertThat(store.estimatedSize()).hasValue(1L);
    }

    @Test
    @DisplayName("different filters are different entries")
    void separatesDifferentFilters() {
        ReservationSearchCriteria unfiltered = ReservationSearchCriteria.unfiltered();
        ReservationSearchCriteria byUser = new ReservationSearchCriteria(
                Optional.of(Email.of(TestFixtures.USER_EMAIL)),
                Set.of(),
                Optional.empty(),
                Optional.empty(),
                0,
                20,
                ReservationSortBy.CREATED_AT,
                SortDirection.DESC);

        when(delegate.count(unfiltered)).thenReturn(1_204L);
        when(delegate.count(byUser)).thenReturn(7L);

        assertThat(query.count(unfiltered)).isEqualTo(1_204L);
        assertThat(query.count(byUser)).isEqualTo(7L);
        assertThat(query.count(unfiltered)).isEqualTo(1_204L);

        verify(delegate, times(1)).count(unfiltered);
        verify(delegate, times(1)).count(byUser);
    }

    @Test
    @DisplayName("the same set of statuses in another order gives the same key")
    void normalisesStatusOrder() {
        ReservationSearchCriteria one = withStatuses(ReservationStatus.PENDING, ReservationStatus.CONFIRMED);
        ReservationSearchCriteria other = withStatuses(ReservationStatus.CONFIRMED, ReservationStatus.PENDING);

        assertThat(CachingReservationSearchQuery.keyOf(one)).isEqualTo(CachingReservationSearchQuery.keyOf(other));
    }

    @Test
    @DisplayName("the date range is part of the key")
    void datesArePartOfTheKey() {
        ReservationSearchCriteria withRange = new ReservationSearchCriteria(
                Optional.empty(),
                Set.of(),
                Optional.of(Instant.parse("2026-01-01T00:00:00Z")),
                Optional.empty(),
                0,
                20,
                ReservationSortBy.CREATED_AT,
                SortDirection.DESC);

        assertThat(CachingReservationSearchQuery.keyOf(withRange))
                .isNotEqualTo(CachingReservationSearchQuery.keyOf(ReservationSearchCriteria.unfiltered()));
    }

    @Test
    @DisplayName("goes back to the database when the TTL expires")
    void expiresAfterTtl() {
        ReservationSearchCriteria criteria = ReservationSearchCriteria.unfiltered();
        when(delegate.count(criteria)).thenReturn(1_204L, 1_205L);

        assertThat(query.count(criteria)).isEqualTo(1_204L);
        clock.advance(TTL.minusSeconds(1));
        assertThat(query.count(criteria)).isEqualTo(1_204L);

        clock.advance(Duration.ofSeconds(1));
        assertThat(query.count(criteria)).isEqualTo(1_205L);
        verify(delegate, times(2)).count(criteria);
    }

    @Test
    @DisplayName("a total of zero is not cached: an old empty page would hide real reservations")
    void doesNotCacheZero() {
        ReservationSearchCriteria criteria = ReservationSearchCriteria.unfiltered();
        when(delegate.count(criteria)).thenReturn(0L, 1L);

        assertThat(query.count(criteria)).isZero();
        assertThat(query.count(criteria))
                .as("the reservation just created shows up right away, without waiting for the TTL")
                .isEqualTo(1L);

        // The second read did return a useful total, and that one is stored.
        verify(delegate, times(2)).count(criteria);
    }

    @Test
    @DisplayName("the page ids are never cached: they are high cardinality and lead to the bodies with PII")
    void neverCachesThePage() {
        ReservationSearchCriteria criteria = ReservationSearchCriteria.unfiltered();
        when(delegate.findPageOfIds(criteria)).thenReturn(List.of(1L, 2L, 3L));

        assertThat(query.findPageOfIds(criteria)).containsExactly(1L, 2L, 3L);
        assertThat(query.findPageOfIds(criteria)).containsExactly(1L, 2L, 3L);

        verify(delegate, times(2)).findPageOfIds(criteria);
        assertThat(store.estimatedSize()).hasValue(0L);
    }

    @Test
    @DisplayName("what is cached is a number and nothing else")
    void storesOnlyANumber() {
        ReservationSearchCriteria criteria = ReservationSearchCriteria.unfiltered();
        when(delegate.count(criteria)).thenReturn(1_204L);

        query.count(criteria);

        assertThat(store.get(CachingReservationSearchQuery.keyOf(criteria))).contains("1204");
    }

    @Test
    @DisplayName("the key does not expose the filter email: it is hashed")
    void keyDoesNotLeakTheEmail() {
        ReservationSearchCriteria byUser = new ReservationSearchCriteria(
                Optional.of(Email.of(TestFixtures.USER_EMAIL)),
                Set.of(),
                Optional.empty(),
                Optional.empty(),
                0,
                20,
                ReservationSortBy.CREATED_AT,
                SortDirection.DESC);

        String key = CachingReservationSearchQuery.keyOf(byUser);

        assertThat(key).startsWith(CacheKeys.RESERVATION_COUNT_PREFIX).doesNotContain(TestFixtures.USER_EMAIL);
    }

    @Test
    @DisplayName("with the cache down it still answers, against the database")
    void degradesWhenTheCacheIsDown() {
        ReservationSearchCriteria criteria = ReservationSearchCriteria.unfiltered();
        FailingCacheStore broken = new FailingCacheStore();
        CachingReservationSearchQuery degraded = new CachingReservationSearchQuery(delegate, broken, TTL);
        when(delegate.count(criteria)).thenReturn(1_204L);

        assertThat(degraded.count(criteria)).isEqualTo(1_204L);
        assertThat(degraded.count(criteria)).isEqualTo(1_204L);

        verify(delegate, times(2)).count(criteria);
    }

    @Test
    @DisplayName("an unreadable value in the cache is a miss, not an error")
    void treatsCorruptValueAsMiss() {
        ReservationSearchCriteria criteria = ReservationSearchCriteria.unfiltered();
        store.put(CachingReservationSearchQuery.keyOf(criteria), "not-a-number", TTL);
        when(delegate.count(criteria)).thenReturn(1_204L);

        assertThat(query.count(criteria)).isEqualTo(1_204L);
        verify(delegate, times(1)).count(criteria);
    }

    @Test
    @DisplayName("requires a delegate, a store and a positive TTL")
    void validatesConstructorArguments() {
        assertThatThrownBy(() -> new CachingReservationSearchQuery(null, store, TTL))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new CachingReservationSearchQuery(delegate, null, TTL))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new CachingReservationSearchQuery(delegate, store, null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new CachingReservationSearchQuery(delegate, store, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);

        verify(delegate, never()).count(org.mockito.ArgumentMatchers.any());
    }

    private static ReservationSearchCriteria withStatuses(ReservationStatus... statuses) {
        return new ReservationSearchCriteria(
                Optional.empty(),
                Set.of(statuses),
                Optional.empty(),
                Optional.empty(),
                0,
                20,
                ReservationSortBy.CREATED_AT,
                SortDirection.DESC);
    }
}
