package com.twa.reservations.infrastructure.adapter.out.airport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.twa.reservations.application.exception.AirportCatalogIntegrationException;
import com.twa.reservations.infrastructure.adapter.out.airport.catalog.CatalogDeadline;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The latency ceiling of the request.
 *
 * <p>The finding this closes is the number: with cities resolved one after
 * another and the contract allowing ten legs —which, chained, are eleven
 * different cities—, a {@code POST} against a hung catalog cost on the order
 * of ninety seconds. More than the 25 s {@code graceful shutdown} and more
 * than the cutoff of any proxy: the user saw a {@code 504} while the server
 * kept going and created the reservation anyway.
 */
@DisplayName("Itinerary time budget")
class BudgetedCityCatalogFanoutTest {

    /** Eleven cities: ten chained legs, which is what the contract allows. */
    private static final List<String> ELEVEN_CITIES =
            List.of("BUE", "SCL", "LIM", "BOG", "MEX", "MIA", "NYC", "MAD", "BCN", "PAR", "LON");

    private static final Duration BUDGET = Duration.ofMillis(1_600);

    @Test
    @DisplayName("eleven cities against a hung catalog answer within the budget")
    void anItineraryAgainstAHungCatalogRespectsTheBudget() {
        // Each city takes five seconds: one after another it would be 55 s.
        CityResolver hung = sleeping(Duration.ofSeconds(5));
        CityResolver fanout = new BudgetedCityCatalogFanout(hung, BUDGET, Clock.systemUTC(), new SimpleMeterRegistry());

        long startedAt = System.nanoTime();
        Map<String, CityResolution> resolutions = fanout.resolve(ELEVEN_CITIES);
        Duration elapsed = Duration.ofNanos(System.nanoTime() - startedAt);

        assertThat(elapsed)
                .as("the budget belongs to the itinerary, not to the city")
                .isLessThan(BUDGET.plusMillis(500));
        assertThat(resolutions).containsOnlyKeys(ELEVEN_CITIES.toArray(String[]::new));
        assertThat(resolutions.values())
                .as("whatever did not answer is treated as unavailable and goes to the fallback; "
                        + "an unvalidated city is never accepted to save time")
                .allMatch(resolution -> resolution.status() == CityResolution.Status.UNAVAILABLE);
    }

    @Test
    @DisplayName("eleven healthy cities cost the slowest one, not the sum")
    void healthyCitiesCostTheSlowestAndNotTheSum() {
        CityResolver slowButHealthy = sleeping(Duration.ofMillis(300), CityResolution.present());
        CityResolver fanout =
                new BudgetedCityCatalogFanout(slowButHealthy, BUDGET, Clock.systemUTC(), new SimpleMeterRegistry());

        long startedAt = System.nanoTime();
        Map<String, CityResolution> resolutions = fanout.resolve(ELEVEN_CITIES);
        Duration elapsed = Duration.ofNanos(System.nanoTime() - startedAt);

        assertThat(resolutions.values()).allMatch(CityResolution::exists);
        assertThat(elapsed)
                .as("one after another it would be 3.3 s; in parallel, a little over 300 ms")
                .isLessThan(Duration.ofMillis(1_500));
    }

    @Test
    @DisplayName("installs the deadline inside each task, so the retry can give up early")
    void installsTheDeadlineInsideEachTask() {
        List<Duration> remaining = new CopyOnWriteArrayList<>();
        CityResolver probe = codes -> {
            remaining.add(CatalogDeadline.remaining(Clock.systemUTC()));
            return answers(codes, CityResolution.present());
        };
        CityResolver fanout =
                new BudgetedCityCatalogFanout(probe, BUDGET, Clock.systemUTC(), new SimpleMeterRegistry());

        fanout.resolve(List.of("BUE", "SCL"));

        assertThat(remaining).hasSize(2).allSatisfy(left -> {
            assertThat(left).isNotNull();
            assertThat(left).isLessThanOrEqualTo(BUDGET);
        });
    }

    @Test
    @DisplayName("a permanent failure of one city propagates: parallelism does not hide it")
    void aPermanentFailurePropagates() {
        CityResolver broken = codes -> {
            throw new AirportCatalogIntegrationException("401 from the catalog");
        };
        CityResolver fanout =
                new BudgetedCityCatalogFanout(broken, BUDGET, Clock.systemUTC(), new SimpleMeterRegistry());

        assertThatThrownBy(() -> fanout.resolve(List.of("BUE"))).isInstanceOf(AirportCatalogIntegrationException.class);
    }

    @Test
    @DisplayName("an empty list starts no task")
    void anEmptyItineraryDoesNothing() {
        List<String> seen = new ArrayList<>();
        CityResolver spy = codes -> {
            seen.addAll(codes);
            return answers(codes, CityResolution.present());
        };

        assertThat(new BudgetedCityCatalogFanout(spy, BUDGET, Clock.systemUTC(), new SimpleMeterRegistry())
                        .resolve(List.of()))
                .isEmpty();
        assertThat(seen).isEmpty();
    }

    private static CityResolver sleeping(Duration delay) {
        return sleeping(delay, CityResolution.present());
    }

    private static CityResolver sleeping(Duration delay, CityResolution resolution) {
        return codes -> {
            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return answers(codes, resolution);
        };
    }

    private static Map<String, CityResolution> answers(Collection<String> codes, CityResolution resolution) {
        Map<String, CityResolution> resolutions = new LinkedHashMap<>();
        codes.forEach(code -> resolutions.put(code, resolution));
        return resolutions;
    }
}
