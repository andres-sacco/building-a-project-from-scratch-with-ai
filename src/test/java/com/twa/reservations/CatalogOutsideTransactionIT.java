package com.twa.reservations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.twa.reservations.application.port.out.AirportCatalogPort;
import com.twa.reservations.support.AbstractPostgresIT;
import com.twa.reservations.support.SecurityTestSupport;
import com.twa.reservations.support.TestFixtures;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * H7: the call to the airport master data no longer happens inside the
 * transaction.
 *
 * <p>The finding: the validation is HTTP with up to three attempts and ~6.5 s
 * worst case <em>per city</em>. Inside {@code @Transactional}, a three-segment
 * itinerary against a degraded catalog held a pool connection for ~26 s; with
 * {@code maximum-pool-size: 20}, twenty such requests exhausted the pool and
 * <b>the whole API</b> returned errors, including the {@code GET}s that neither
 * touch the catalog nor write anything.
 *
 * <p>The structural rule is set by {@code HexagonalArchitectureTest}: no class
 * with a transactional method can reach the catalog. This tests it from the
 * behavior, which is what the user experienced.
 */
@AutoConfigureMockMvc
@DisplayName("H7: a slow catalog does not exhaust the connection pool")
class CatalogOutsideTransactionIT extends AbstractPostgresIT {

    private static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";

    /** More than the pool's {@code connection-timeout} (3 s). */
    private static final Duration CATALOG_DELAY = Duration.ofMillis(1_500);

    /** More than the pool connections: it is what used to exhaust it. */
    private static final int CONCURRENT_WRITES = 24;

    @Autowired
    private MockMvc mockMvc;

    @MockitoSpyBean
    private AirportCatalogPort airportCatalog;

    @Test
    @DisplayName("twenty-four creations against a slow catalog do not prevent reading a reservation")
    void aSlowCatalogDoesNotBlockReads() throws Exception {
        // An existing reservation to read, created while the catalog is still fast.
        String existing = createReservation();

        // Now the catalog degrades: each query takes 1.5 s.
        doAnswer(invocation -> {
                    Thread.sleep(CATALOG_DELAY.toMillis());
                    return java.util.Set.of();
                })
                .when(airportCatalog)
                .unknown(org.mockito.ArgumentMatchers.anyCollection());

        CountDownLatch start = new CountDownLatch(1);
        AtomicLong slowestRead = new AtomicLong();

        try (ExecutorService pool = Executors.newFixedThreadPool(CONCURRENT_WRITES + 1)) {
            List<Future<?>> writes = new java.util.ArrayList<>();
            for (int i = 0; i < CONCURRENT_WRITES; i++) {
                writes.add(pool.submit(() -> {
                    start.await();
                    createReservation();
                    return null;
                }));
            }

            Future<?> reads = pool.submit(() -> {
                start.await();
                // While the writes wait for the catalog, we read.
                for (int i = 0; i < 20; i++) {
                    long startedAt = System.nanoTime();
                    mockMvc.perform(get("/v1/reservations/{id}", existing).with(SecurityTestSupport.asOwner()))
                            .andExpect(status().isOk());
                    slowestRead.accumulateAndGet((System.nanoTime() - startedAt) / 1_000_000, Math::max);
                }
                return null;
            });

            start.countDown();
            reads.get(60, TimeUnit.SECONDS);
            for (Future<?> write : writes) {
                write.get(60, TimeUnit.SECONDS);
            }
        }

        // This used to fail with the pool timeout: the twenty connections were
        // held by transactions waiting on HTTP. Now the writes wait for the
        // catalog WITHOUT holding a connection, so the read goes right past
        // them.
        assertThat(slowestRead.get())
                .as("the slowest GET while %d writes wait for the catalog", CONCURRENT_WRITES)
                .isLessThan(CATALOG_DELAY.toMillis());
        assertThat(countRows("reservation")).isEqualTo(CONCURRENT_WRITES + 1L);
    }

    private String createReservation() throws Exception {
        Instant departure = Instant.now().plus(Duration.ofDays(30)).truncatedTo(ChronoUnit.SECONDS);
        String body = """
                {"itinerary":{"price":1250.50,"currency":"USD","segments":[
                   {"originAirportCode":"EZE","destinationAirportCode":"SCL",
                    "airline":"%s","departureAt":"%s"}]},
                 "passengers":[{"firstName":"Ana","lastName":"Pérez",
                    "birthDate":"1990-05-20","documentNumber":"30123456"}]}
                """.formatted(TestFixtures.AIRLINE, departure);

        String location = mockMvc.perform(post("/v1/reservations")
                        .with(SecurityTestSupport.asOwner())
                        .header(IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn()
                .getResponse()
                .getHeader(HttpHeaders.LOCATION);
        return location == null ? "" : location.substring(location.lastIndexOf('/') + 1);
    }
}
