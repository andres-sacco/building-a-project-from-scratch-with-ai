package com.twa.reservations.infrastructure.adapter.out.airport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.twa.reservations.application.exception.AirportCatalogIntegrationException;
import com.twa.reservations.application.exception.AirportCatalogUnavailableException;
import com.twa.reservations.domain.model.AirportCode;
import com.twa.reservations.infrastructure.cache.CacheKeys;
import com.twa.reservations.infrastructure.cache.FailingCacheStore;
import com.twa.reservations.infrastructure.cache.InMemoryCacheStore;
import com.twa.reservations.infrastructure.resilience.Degradation;
import com.twa.reservations.infrastructure.resilience.DegradationRecorder;
import com.twa.reservations.support.MutableClock;
import com.twa.reservations.support.TestFixtures;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * The cache decorator and <em>stale-while-error</em>, rewritten on top of the
 * port's bulk signature.
 *
 * <p>The previous tests verified the same things one code at a time, which was
 * the only possible way with {@code boolean exists(AirportCode)}. All the
 * behaviors they verified were kept, and the three the audit asked for, which
 * could not be written before, were added: a permanent failure is not hidden,
 * an expired negative is not served, and no degraded response goes out
 * without leaving a trace.
 */
@DisplayName("CachingAirportCatalog")
class CachingAirportCatalogTest {

    private static final Duration POSITIVE_TTL = Duration.ofMinutes(30);
    private static final Duration NEGATIVE_TTL = Duration.ofMinutes(5);
    private static final Duration STALE_WINDOW = Duration.ofHours(2);
    private static final CachingAirportCatalog.Ttl TTL =
            new CachingAirportCatalog.Ttl(POSITIVE_TTL, NEGATIVE_TTL, STALE_WINDOW);

    private MutableClock clock;
    private InMemoryCacheStore store;
    private RecordingResolver delegate;
    private MeterRegistry registry;
    private CachingAirportCatalog catalog;

    @BeforeEach
    void setUp() {
        clock = MutableClock.at(TestFixtures.NOW);
        store = new InMemoryCacheStore(clock, 1_000);
        delegate = new RecordingResolver();
        registry = new SimpleMeterRegistry();
        catalog = new CachingAirportCatalog(delegate, store, TTL, clock, new DegradationRecorder(registry), () -> true);
        Degradation.clear();
    }

    @AfterEach
    void clearDegradation() {
        Degradation.clear();
    }

    // =================================================================
    // Cache
    // =================================================================

    @Nested
    @DisplayName("Cache")
    class Caching {

        @Test
        @DisplayName("queries the origin only once for the same code")
        void cachesPositiveResult() {
            delegate.answer(TestFixtures.EZE, CityResolution.present());

            assertThat(unknown(TestFixtures.EZE)).isEmpty();
            assertThat(unknown(TestFixtures.EZE)).isEmpty();
            assertThat(unknown(TestFixtures.EZE)).isEmpty();

            assertThat(delegate.callsFor("EZE")).isEqualTo(1);
        }

        @Test
        @DisplayName("also caches negative answers")
        void cachesNegativeResult() {
            delegate.answer(TestFixtures.EZE, CityResolution.absent());

            assertThat(unknown(TestFixtures.EZE)).containsExactly(TestFixtures.EZE);
            assertThat(unknown(TestFixtures.EZE)).containsExactly(TestFixtures.EZE);

            assertThat(delegate.callsFor("EZE")).isEqualTo(1);
        }

        @Test
        @DisplayName("resolves the whole itinerary with a single trip to the origin")
        void resolvesTheWholeItineraryInOneGo() {
            delegate.answer(TestFixtures.EZE, CityResolution.present());
            delegate.answer(TestFixtures.SCL, CityResolution.present());
            delegate.answer(TestFixtures.MAD, CityResolution.absent());

            assertThat(catalog.unknown(List.of(TestFixtures.EZE, TestFixtures.SCL, TestFixtures.MAD)))
                    .containsExactly(TestFixtures.MAD);
            assertThat(delegate.invocations())
                    .as("a single trip: that is what enables parallelism and the budget")
                    .isEqualTo(1);
        }

        @Test
        @DisplayName("only goes to the origin for what is not fresh in the cache")
        void onlyResolvesWhatIsMissing() {
            delegate.answer(TestFixtures.EZE, CityResolution.present());
            unknown(TestFixtures.EZE);

            delegate.answer(TestFixtures.SCL, CityResolution.present());
            catalog.unknown(List.of(TestFixtures.EZE, TestFixtures.SCL));

            assertThat(delegate.callsFor("EZE")).isEqualTo(1);
            assertThat(delegate.callsFor("SCL")).isEqualTo(1);
        }

        @Test
        @DisplayName("queries the origin again when the TTL expires")
        void refreshesAfterTtl() {
            delegate.answer(TestFixtures.EZE, CityResolution.present());
            assertThat(unknown(TestFixtures.EZE)).isEmpty();

            clock.advance(POSITIVE_TTL.minusSeconds(1));
            assertThat(unknown(TestFixtures.EZE)).isEmpty();
            assertThat(delegate.callsFor("EZE")).isEqualTo(1);

            clock.advance(Duration.ofSeconds(1));
            delegate.answer(TestFixtures.EZE, CityResolution.absent());
            assertThat(unknown(TestFixtures.EZE)).containsExactly(TestFixtures.EZE);
            assertThat(delegate.callsFor("EZE")).isEqualTo(2);
        }

        @Test
        @DisplayName("the negative expires before the positive: a newly added city is not rejected for half an hour")
        void negativeResultsExpireSooner() {
            delegate.answer(TestFixtures.EZE, CityResolution.absent());
            assertThat(unknown(TestFixtures.EZE)).containsExactly(TestFixtures.EZE);

            clock.advance(NEGATIVE_TTL.minusSeconds(1));
            assertThat(unknown(TestFixtures.EZE)).containsExactly(TestFixtures.EZE);
            assertThat(delegate.callsFor("EZE")).isEqualTo(1);

            clock.advance(Duration.ofSeconds(1));
            delegate.answer(TestFixtures.EZE, CityResolution.present());
            assertThat(unknown(TestFixtures.EZE)).isEmpty();
            assertThat(delegate.callsFor("EZE")).isEqualTo(2);
        }

        @Test
        @DisplayName("the cache only holds a boolean and an instant: nothing sensitive")
        void storesNothingSensitive() {
            delegate.answer(TestFixtures.EZE, CityResolution.present());
            unknown(TestFixtures.EZE);

            assertThat(store.get(CacheKeys.CITY_PREFIX + "EZE"))
                    .hasValueSatisfying(value -> assertThat(value).matches("(true|false)@\\d+"));
        }

        @Test
        @DisplayName("with the cache down it keeps answering, going to the origin every time")
        void degradesToOriginWhenTheCacheIsDown() {
            FailingCacheStore broken = new FailingCacheStore();
            CachingAirportCatalog degraded = new CachingAirportCatalog(delegate, broken, TTL, clock);
            delegate.answer(TestFixtures.EZE, CityResolution.present());

            assertThat(degraded.unknown(List.of(TestFixtures.EZE))).isEmpty();
            assertThat(degraded.unknown(List.of(TestFixtures.EZE))).isEmpty();

            assertThat(delegate.callsFor("EZE")).isEqualTo(2);
        }

        @Test
        @DisplayName("invalidate deletes the key and forces a new query")
        void invalidateClearsTheKey() {
            delegate.answer(TestFixtures.EZE, CityResolution.present());
            unknown(TestFixtures.EZE);

            catalog.invalidate(TestFixtures.EZE);

            assertThat(store.get(CacheKeys.CITY_PREFIX + "EZE")).isEmpty();
            unknown(TestFixtures.EZE);
            assertThat(delegate.callsFor("EZE")).isEqualTo(2);
        }

        @Test
        @DisplayName("an empty list touches neither the cache nor the origin")
        void handlesEmptyInput() {
            assertThat(catalog.unknown(List.of())).isEmpty();
            assertThat(delegate.invocations()).isZero();
        }
    }

    // =================================================================
    // Fallback
    // =================================================================

    @Nested
    @DisplayName("Fallback")
    class Fallback {

        @Test
        @DisplayName("finding 1: with the origin marked as down, the chain is not called")
        void doesNotCallTheOriginWhenItIsKnownToBeDown() {
            delegate.answer(TestFixtures.EZE, CityResolution.present());
            unknown(TestFixtures.EZE);
            clock.advance(POSITIVE_TTL.plusMinutes(1));

            CachingAirportCatalog withOpenCircuit = new CachingAirportCatalog(
                    delegate, store, TTL, clock, new DegradationRecorder(registry), () -> false);

            int before = delegate.invocations();
            assertThat(withOpenCircuit.unknown(List.of(TestFixtures.EZE)))
                    .as("the last known value is served")
                    .isEmpty();

            assertThat(delegate.invocations())
                    .as("the fallback is no longer the slow path: not a single call to the origin")
                    .isEqualTo(before);
            assertThat(degradedCount("circuit_open")).isEqualTo(1);
        }

        @Test
        @DisplayName("if the catalog goes down, it serves the last known value even if expired")
        void servesStaleValueWhenOriginFails() {
            delegate.answer(TestFixtures.EZE, CityResolution.present());
            assertThat(unknown(TestFixtures.EZE)).isEmpty();

            clock.advance(POSITIVE_TTL.plusMinutes(1));
            delegate.answer(TestFixtures.EZE, CityResolution.unavailable("retries_exhausted"));

            assertThat(unknown(TestFixtures.EZE))
                    .as("expired value served because the origin did not answer")
                    .isEmpty();
        }

        @Test
        @DisplayName("after the grace window there is nothing old left to serve, and the failure propagates")
        void stopsServingStaleAfterTheGraceWindow() {
            delegate.answer(TestFixtures.EZE, CityResolution.present());
            unknown(TestFixtures.EZE);

            clock.advance(POSITIVE_TTL.plus(STALE_WINDOW));
            delegate.answer(TestFixtures.EZE, CityResolution.unavailable("retries_exhausted"));

            assertThatThrownBy(() -> unknown(TestFixtures.EZE)).isInstanceOf(AirportCatalogUnavailableException.class);
        }

        @Test
        @DisplayName(
                "with nothing stored, the catalog failure propagates: returning false would reject valid reservations")
        void propagatesFailureOnColdCache() {
            delegate.answer(TestFixtures.EZE, CityResolution.unavailable("retries_exhausted"));

            assertThatThrownBy(() -> unknown(TestFixtures.EZE))
                    .isInstanceOf(AirportCatalogUnavailableException.class)
                    .hasMessageContaining("EZE");

            assertThat(registry.find(DegradationRecorder.EXHAUSTED).counter()).isNotNull();
            assertThat(registry.find(DegradationRecorder.EXHAUSTED).counter().count())
                    .isEqualTo(1);
        }

        @Test
        @DisplayName("does not store exceptions: a catalog outage does not poison the cache")
        void doesNotCacheFailures() {
            delegate.answer(TestFixtures.EZE, CityResolution.unavailable("retries_exhausted"));
            assertThatThrownBy(() -> unknown(TestFixtures.EZE)).isInstanceOf(AirportCatalogUnavailableException.class);

            delegate.answer(TestFixtures.EZE, CityResolution.present());
            assertThat(unknown(TestFixtures.EZE)).isEmpty();
        }

        @Test
        @DisplayName("finding 5: an expired negative is NOT served; a 503 goes out, not a 400 that lies")
        void neverServesAStaleNegative() {
            delegate.answer(TestFixtures.EZE, CityResolution.absent());
            assertThat(unknown(TestFixtures.EZE)).containsExactly(TestFixtures.EZE);

            // The negative TTL passes but we are still WELL inside the grace
            // window: with the previous policy, the old "does not exist" was
            // served here and the user got a 400 UNKNOWN_AIRPORT for an
            // airport that does exist, which is not retryable.
            clock.advance(NEGATIVE_TTL.plusMinutes(10));
            delegate.answer(TestFixtures.EZE, CityResolution.unavailable("retries_exhausted"));

            assertThatThrownBy(() -> unknown(TestFixtures.EZE))
                    .as("a retryable and honest 503, not a 400 for a correct itinerary")
                    .isInstanceOf(AirportCatalogUnavailableException.class);
        }

        @Test
        @DisplayName("finding 4: a permanent failure is NOT hidden behind the old value")
        void doesNotHideAPermanentFailure() {
            delegate.answer(TestFixtures.EZE, CityResolution.present());
            unknown(TestFixtures.EZE);
            clock.advance(POSITIVE_TTL.plusMinutes(1));

            delegate.failWith(new AirportCatalogIntegrationException("The catalog rejected the query with 401"));

            assertThatThrownBy(() -> unknown(TestFixtures.EZE))
                    .as("an expired credential has to show up today, not two and a half hours from now")
                    .isInstanceOf(AirportCatalogIntegrationException.class);
        }

        @Test
        @DisplayName("finding 13: every degraded response leaves a metric, the data age and a mark for the header")
        void everyDegradedResponseLeavesATrace() {
            delegate.answer(TestFixtures.EZE, CityResolution.present());
            unknown(TestFixtures.EZE);

            clock.advance(POSITIVE_TTL.plusMinutes(30));
            delegate.answer(TestFixtures.EZE, CityResolution.unavailable("budget_exhausted"));

            assertThat(unknown(TestFixtures.EZE)).isEmpty();

            assertThat(degradedCount("budget_exhausted"))
                    .as("the metric carries the reason, not just the count")
                    .isEqualTo(1);
            assertThat(registry.find(DegradationRecorder.STALE_AGE)
                            .timer()
                            .totalTime(java.util.concurrent.TimeUnit.MINUTES))
                    .as("and the age of the data served")
                    .isEqualTo(30.0);
            assertThat(Degradation.sources())
                    .as("and the mark that the edge filter turns into X-Degraded")
                    .containsExactly(CachingAirportCatalog.DEPENDENCY);
        }
    }

    // =================================================================
    // Construction
    // =================================================================

    @Test
    @DisplayName("requires a delegate, a store, a positive TTL and a clock")
    void validatesConstructorArguments() {
        assertThatThrownBy(() -> new CachingAirportCatalog(null, store, TTL, clock))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new CachingAirportCatalog(delegate, null, TTL, clock))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new CachingAirportCatalog(delegate, store, null, clock))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new CachingAirportCatalog(delegate, store, TTL, null))
                .isInstanceOf(NullPointerException.class);

        assertThatThrownBy(() -> new CachingAirportCatalog.Ttl(Duration.ZERO, NEGATIVE_TTL, STALE_WINDOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CachingAirportCatalog.Ttl(POSITIVE_TTL, Duration.ofMinutes(-1), STALE_WINDOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CachingAirportCatalog.Ttl(POSITIVE_TTL, NEGATIVE_TTL, Duration.ofMinutes(-1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // =================================================================
    // Support
    // =================================================================

    private Set<AirportCode> unknown(AirportCode code) {
        return catalog.unknown(List.of(code));
    }

    private double degradedCount(String reason) {
        var counter = registry.find(DegradationRecorder.SERVED)
                .tags(Tags.of("dependency", CachingAirportCatalog.DEPENDENCY, "reason", reason))
                .counter();
        return counter == null ? 0 : counter.count();
    }

    /**
     * Fake resolver that counts per code. It replaces the Mockito mock: with
     * the bulk signature, what has to be verified is which codes went to the
     * origin and how many times, and keeping the count by hand is more
     * readable than one {@code ArgumentCaptor} per assertion.
     *
     */
    private static final class RecordingResolver implements CityResolver {

        private final Map<String, CityResolution> answers = new LinkedHashMap<>();
        private final Map<String, AtomicInteger> calls = new LinkedHashMap<>();
        private final List<String> seen = new ArrayList<>();
        private RuntimeException failure;
        private int invocations;

        void answer(AirportCode code, CityResolution resolution) {
            answers.put(code.value(), resolution);
        }

        void failWith(RuntimeException error) {
            this.failure = error;
        }

        int callsFor(String code) {
            AtomicInteger counter = calls.get(code);
            return counter == null ? 0 : counter.get();
        }

        int invocations() {
            return invocations;
        }

        @Override
        public Map<String, CityResolution> resolve(Collection<String> codes) {
            invocations++;
            if (failure != null) {
                throw failure;
            }
            Map<String, CityResolution> resolutions = new LinkedHashMap<>();
            for (String code : codes) {
                seen.add(code);
                calls.computeIfAbsent(code, ignored -> new AtomicInteger()).incrementAndGet();
                resolutions.put(code, answers.getOrDefault(code, CityResolution.absent()));
            }
            return resolutions;
        }
    }
}
