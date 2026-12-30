package com.twa.reservations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sun.net.httpserver.HttpServer;
import com.twa.reservations.infrastructure.adapter.in.rest.DegradationHeaderFilter;
import com.twa.reservations.infrastructure.adapter.out.airport.CachingAirportCatalog;
import com.twa.reservations.infrastructure.config.ResilienceConfiguration;
import com.twa.reservations.infrastructure.resilience.Circuit;
import com.twa.reservations.infrastructure.resilience.DegradationRecorder;
import com.twa.reservations.support.AbstractPostgresIT;
import com.twa.reservations.support.SecurityTestSupport;
import com.twa.reservations.support.TestFixtures;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

/**
 * The request path with the catalog down, measured end to end.
 *
 * <p>It is the test of the most expensive finding of the audit: with the cache
 * populated and the catalog hung, a ten-segment {@code POST} returned
 * {@code 201} <strong>after about ninety seconds</strong> and fired more than
 * thirty requests against a provider that was already struggling. The fallback
 * that existed to make the outage invisible was exactly what produced the
 * worst request in the system.
 *
 * <p>The fake catalog is a JDK {@link HttpServer} and not a
 * {@code MockRestServiceServer} because what has to be simulated ("accepts the
 * connection and never answers") is precisely what a client mock cannot do:
 * that is where the failure mode that matters lives.
 */
@AutoConfigureMockMvc
@DisplayName("City catalog resilience (PostgreSQL + fake catalog)")
class CatalogResilienceIT extends AbstractPostgresIT {

    private static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";

    /** Ten chained segments: eleven different cities, the maximum of the contract. */
    private static final List<String> ROUTE =
            List.of("EZE", "SCL", "LIM", "BOG", "MEX", "MIA", "NYC", "MAD", "BCN", "PAR", "LON");

    /** The declared ceiling of the {@code POST}, with the breakdown in {@code LatencyBudgetTest}. */
    private static final Duration POST_CEILING = Duration.ofMillis(4_200);

    private static final HungCatalog CATALOG = new HungCatalog();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private MeterRegistry registry;

    @Autowired
    private Circuit catalogCircuit;

    @DynamicPropertySource
    static void catalogProperties(DynamicPropertyRegistry registry) {
        CATALOG.start();
        registry.add("reservations.airport-catalog.base-url", CATALOG::baseUrl);
        // Small thresholds so the circuit decides within a test instead of
        // within an incident: the logic is the same, the production numbers
        // are in application.yml.
        registry.add("reservations.airport-catalog.circuit-breaker.sliding-window-size", () -> 20);
        registry.add("reservations.airport-catalog.circuit-breaker.minimum-number-of-calls", () -> 5);
        registry.add("reservations.airport-catalog.circuit-breaker.wait-duration-in-open-state", () -> "500ms");
        registry.add("reservations.airport-catalog.circuit-breaker.permitted-calls-in-half-open-state", () -> 2);
        // Freshness TTL at the minimum and grace window intact: this way each
        // request asks the origin again (which is the path this test measures)
        // but the last known value is still available for the fallback. With
        // the 30 m of production, the second POST would be resolved entirely
        // from the cache and there would be nothing to measure.
        registry.add("reservations.airport-catalog.cache-ttl", () -> "1ms");
        registry.add("reservations.airport-catalog.negative-cache-ttl", () -> "1ms");
        registry.add("reservations.airport-catalog.stale-while-error", () -> "2h");
    }

    @Autowired
    @org.springframework.beans.factory.annotation.Qualifier("cityCatalogCacheStore")
    private com.twa.reservations.infrastructure.cache.CacheStore cityCache;

    @BeforeEach
    void resetCatalog() {
        CATALOG.healthy();
        catalogCircuit.breaker().reset();
        // The context is shared between the methods of the class: without
        // emptying the cache, the "cold cache" of one test would be the warm
        // cache of the previous one and the assertion would test nothing.
        ROUTE.forEach(code -> cityCache.evict(com.twa.reservations.infrastructure.cache.CacheKeys.CITY_PREFIX + code));
    }

    @Test
    @DisplayName("findings 1 and 12: with the cache populated and the catalog hung, the POST stays within its ceiling")
    void aHungCatalogWithAWarmCacheStaysInsideTheBudget() throws Exception {
        // Warm cache: this POST resolves the eleven cities against a healthy
        // catalog.
        createReservation().andExpect(status().isCreated());

        CATALOG.hang();
        int before = CATALOG.requests();

        long startedAt = System.nanoTime();
        MvcResult result = createReservation().andExpect(status().isCreated()).andReturn();
        Duration elapsed = Duration.ofNanos(System.nanoTime() - startedAt);

        assertThat(elapsed)
                .as("it used to be ~90 s: eleven cities × three attempts × (connect + read), in series")
                .isLessThan(POST_CEILING);
        assertThat(result.getResponse().getHeader(DegradationHeaderFilter.HEADER))
                .as("the reservation was created with stale data, and the response says so")
                .isEqualTo(CachingAirportCatalog.DEPENDENCY);
        assertThat(CATALOG.requests() - before)
                .as("the parallel fan-out makes at most one attempt per city, not three in series")
                .isLessThanOrEqualTo(ROUTE.size());
        assertThat(degradedResponses()).as("and it is counted, with its reason").isPositive();
    }

    @Test
    @DisplayName("with nothing stored and the catalog down: 503 with Retry-After, never a 400 that lies")
    void aColdCacheAgainstADeadCatalogAnswers503() throws Exception {
        CATALOG.hang();

        long startedAt = System.nanoTime();
        MvcResult result =
                createReservation().andExpect(status().isServiceUnavailable()).andReturn();
        Duration elapsed = Duration.ofNanos(System.nanoTime() - startedAt);

        assertThat(elapsed).isLessThan(POST_CEILING);
        assertThat(result.getResponse().getHeader(HttpHeaders.RETRY_AFTER))
                .as("retryable and honest: the airport may exist, we could not find out")
                .isNotNull();
        assertThat(result.getResponse().getContentAsString()).contains("AIRPORT_CATALOG_UNAVAILABLE");
    }

    @Test
    @DisplayName("the circuit opens with the catalog down and stops paying for the trip")
    void theCircuitOpensAndStopsPayingForTheTrip() throws Exception {
        CATALOG.hang();

        // A few requests are enough to reach the minimum number of calls.
        for (int i = 0; i < 3; i++) {
            createReservation().andReturn();
        }

        Awaitility.await()
                .atMost(Duration.ofSeconds(30))
                .until(() -> catalogCircuit.state() == CircuitBreaker.State.OPEN);

        int before = CATALOG.requests();
        createReservation().andReturn();

        assertThat(CATALOG.requests())
                .as("with the circuit open, the down provider does not receive a single request more")
                .isEqualTo(before);
    }

    @Test
    @DisplayName("the circuit closes by itself when the catalog comes back: no restart and no intervention")
    void theCircuitClosesByItselfWhenTheCatalogComesBack() throws Exception {
        CATALOG.hang();
        for (int i = 0; i < 3; i++) {
            createReservation().andReturn();
        }
        Awaitility.await()
                .atMost(Duration.ofSeconds(30))
                .until(() -> catalogCircuit.state() == CircuitBreaker.State.OPEN);

        CATALOG.healthy();

        // Automatic transition to half-open: it does not depend on traffic
        // arriving, which is the constraint "an open circuit cannot be
        // permanent".
        Awaitility.await()
                .atMost(Duration.ofSeconds(30))
                .until(() -> catalogCircuit.state() == CircuitBreaker.State.HALF_OPEN);

        Awaitility.await().atMost(Duration.ofSeconds(40)).untilAsserted(() -> {
            createReservation().andReturn();
            assertThat(catalogCircuit.state()).isEqualTo(CircuitBreaker.State.CLOSED);
        });
    }

    @Test
    @DisplayName("a 404 from the catalog does not open the circuit: it is an answer, not a failure")
    void aNotFoundNeverOpensTheCircuit() throws Exception {
        CATALOG.unknownCities();

        for (int i = 0; i < 5; i++) {
            createReservation().andExpect(status().isBadRequest());
        }

        assertThat(catalogCircuit.state())
                .as("a burst of mistyped codes cannot stop healthy traffic")
                .isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    @DisplayName("the circuit state is published as a metric")
    void theCircuitStateIsPublished() {
        assertThat(registry.find("resilience4j.circuitbreaker.state")
                        .tag("name", ResilienceConfiguration.CATALOG_CIRCUIT)
                        .gauges())
                .as("without this series there is no way to find out the system is degraded")
                .isNotEmpty();
    }

    // -----------------------------------------------------------------

    private double degradedResponses() {
        return registry
                .find(DegradationRecorder.SERVED)
                .tag("dependency", CachingAirportCatalog.DEPENDENCY)
                .counters()
                .stream()
                .mapToDouble(io.micrometer.core.instrument.Counter::count)
                .sum();
    }

    private org.springframework.test.web.servlet.ResultActions createReservation() throws Exception {
        Instant departure = Instant.now().plus(Duration.ofDays(30)).truncatedTo(ChronoUnit.SECONDS);
        List<String> segments = new ArrayList<>();
        for (int i = 0; i < ROUTE.size() - 1; i++) {
            segments.add("""
                    {"originAirportCode":"%s","destinationAirportCode":"%s",
                     "airline":"%s","departureAt":"%s"}""".formatted(
                    ROUTE.get(i), ROUTE.get(i + 1), TestFixtures.AIRLINE, departure.plus(Duration.ofHours(i * 6L))));
        }
        String body = """
                {"itinerary":{"price":1250.50,"currency":"USD","segments":[%s]},
                 "passengers":[{"firstName":"Ana","lastName":"Pérez",
                    "birthDate":"1990-05-20","documentNumber":"30123456"}]}
                """.formatted(String.join(",", segments));

        return mockMvc.perform(post("/v1/reservations")
                .with(SecurityTestSupport.asOwner())
                .header(IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    /**
     * Fake catalog with three modes: healthy, "I do not know that city" and
     * hung (it accepts the connection and never answers). The third one is the
     * one that matters and the one that cannot be simulated without a real
     * socket.
     */
    private static final class HungCatalog {

        private final AtomicBoolean hung = new AtomicBoolean();
        private final AtomicBoolean unknown = new AtomicBoolean();
        private final AtomicInteger requests = new AtomicInteger();
        private HttpServer server;

        synchronized void start() {
            if (server != null) {
                return;
            }
            try {
                server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            } catch (IOException e) {
                throw new IllegalStateException("Could not start the fake catalog", e);
            }
            server.createContext("/api/flights/catalog/city/", exchange -> {
                requests.incrementAndGet();
                try (InputStream body = exchange.getRequestBody()) {
                    body.readAllBytes();
                }
                if (hung.get()) {
                    // It neither answers nor closes: the request keeps waiting
                    // until OUR read timeout cuts it, which is the point.
                    return;
                }
                String path = exchange.getRequestURI().getPath();
                String code = path.substring(path.lastIndexOf('/') + 1);
                if (unknown.get()) {
                    exchange.sendResponseHeaders(404, -1);
                    exchange.close();
                    return;
                }
                byte[] payload =
                        ("{\"code\":\"" + code + "\",\"name\":\"" + code + "\"}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, payload.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(payload);
                }
            });
            // Virtual threads: in hung mode, each request holds a thread of
            // the fake server until its timeout cuts it.
            server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
            server.start();
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/api/flights/catalog";
        }

        void hang() {
            hung.set(true);
            unknown.set(false);
        }

        void unknownCities() {
            hung.set(false);
            unknown.set(true);
        }

        void healthy() {
            hung.set(false);
            unknown.set(false);
        }

        int requests() {
            return requests.get();
        }
    }
}
