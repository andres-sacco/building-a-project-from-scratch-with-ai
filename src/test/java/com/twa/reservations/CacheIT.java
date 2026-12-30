package com.twa.reservations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.twa.reservations.infrastructure.cache.CacheStore;
import com.twa.reservations.infrastructure.cache.MeteredCacheStore;
import com.twa.reservations.support.AbstractPostgresIT;
import com.twa.reservations.support.SecurityTestSupport;
import com.twa.reservations.support.TestFixtures;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * The cache, plugged in: real context, real PostgreSQL, real HTTP and
 * <strong>no Redis</strong>.
 *
 * <p>That last part is the point. The unit tests check each decorator against
 * a fake store; what is left to verify is that the whole application starts
 * and works with the cache degraded to the in-memory fallback, because it is an
 * explicit design constraint: enabling Redis has to be a configuration change,
 * not a requirement to start up.
 *
 * <p>And along the way it closes the case the cache design has to rule out: a
 * write that still lets a {@code 304} be served with the old version, so the
 * client ends up hitting an avoidable {@code 409}.
 */
@AutoConfigureMockMvc
@DisplayName("API cache (PostgreSQL, no Redis)")
class CacheIT extends AbstractPostgresIT {

    private static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private MeterRegistry meterRegistry;

    private Instant departure;

    @BeforeEach
    void prepare() {
        departure = Instant.now().plus(Duration.ofDays(30)).truncatedTo(ChronoUnit.SECONDS);
    }

    @Test
    @DisplayName("starts without Redis: the three caches stay in memory and metered")
    void startsWithoutRedis() {
        assertThat(context.getBeanNamesForType(CacheStore.class))
                .containsExactlyInAnyOrder(
                        "cityCatalogCacheStore", "reservationCountCacheStore", "reservationVersionCacheStore");

        for (String name : context.getBeanNamesForType(CacheStore.class)) {
            assertThat(context.getBean(name, CacheStore.class))
                    .as("store '%s' is instrumented", name)
                    .isInstanceOf(MeteredCacheStore.class);
            assertThat(context.getBean(name, CacheStore.class).estimatedSize())
                    .as("store '%s' is the in-memory fallback, which does report its size", name)
                    .isPresent();
        }
    }

    @Test
    @DisplayName("the cache metrics are exposed through Actuator, tagged by cache")
    void publishesCacheMetrics() throws Exception {
        String id = createReservation();

        mockMvc.perform(get("/v1/reservations/{id}", id).with(asUser())).andExpect(status().isOk());
        mockMvc.perform(get("/v1/reservations/{id}", id).with(asUser()).header(HttpHeaders.IF_NONE_MATCH, "\"0\""))
                .andExpect(status().isNotModified());

        assertThat(meterRegistry
                        .get(MeteredCacheStore.GETS)
                        .tags(Tags.of("cache", "reservation-version", "result", "hit"))
                        .counter()
                        .count())
                .as("hits of the version cache")
                .isPositive();
        assertThat(meterRegistry
                        .get(MeteredCacheStore.SIZE)
                        .tags(Tags.of("cache", "reservation-version"))
                        .gauge()
                        .value())
                .as("live entries")
                .isPositive();

        mockMvc.perform(get("/actuator/metrics/" + MeteredCacheStore.GETS).with(asUser()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.availableTags[?(@.tag == 'cache')]").exists());
    }

    @Test
    @DisplayName("a conditional read answers 304 without a body")
    void servesNotModified() throws Exception {
        String id = createReservation();

        mockMvc.perform(get("/v1/reservations/{id}", id).with(asUser()))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"0\""))
                .andExpect(
                        header().string(HttpHeaders.CACHE_CONTROL, org.hamcrest.Matchers.containsString("no-store")));

        mockMvc.perform(get("/v1/reservations/{id}", id).with(asUser()).header(HttpHeaders.IF_NONE_MATCH, "\"0\""))
                .andExpect(status().isNotModified())
                .andExpect(header().string("ETag", "\"0\""))
                .andExpect(content().string(""));
    }

    @Test
    @DisplayName("after a change, the old ETag no longer gives 304 and the next PUT does not hit a 409")
    void aWriteNeverLeavesAStale304() throws Exception {
        String id = createReservation();

        // The client reads and version 0 stays cached on the server side.
        mockMvc.perform(get("/v1/reservations/{id}", id).with(asUser()).header(HttpHeaders.IF_NONE_MATCH, "\"0\""))
                .andExpect(status().isNotModified());

        mockMvc.perform(put("/v1/reservations/{id}", id)
                        .with(asUser())
                        .header(HttpHeaders.IF_MATCH, "\"0\"")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody(departure)))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"1\""));

        // If this returned 304, the client would keep believing it is on
        // version 0 and its next If-Match would give 409 without anything
        // having really changed. That is the avoidable 409 the design rules out.
        mockMvc.perform(get("/v1/reservations/{id}", id).with(asUser()).header(HttpHeaders.IF_NONE_MATCH, "\"0\""))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"1\""));

        mockMvc.perform(put("/v1/reservations/{id}", id)
                        .with(asUser())
                        .header(HttpHeaders.IF_MATCH, "\"1\"")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody(departure.plus(Duration.ofDays(1)))))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("the list total is cached, but a new reservation still shows up on the page")
    void theCachedCountNeverHidesRows() throws Exception {
        createReservation();

        mockMvc.perform(get("/v1/reservations").with(asUser()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", org.hamcrest.Matchers.hasSize(1)));

        createReservation();

        // What is verified is the practical consequence of not invalidating
        // the total: 'page.totalElements' may come from the cache and be stale
        // (it is a hint for the UI, not an invariant), but the items are always
        // queried, so the new reservation shows up right away. On purpose,
        // nothing is asserted about the total: this context is shared across
        // tests and the database is truncated behind the cache, which is the
        // extreme version of the same lag.
        mockMvc.perform(get("/v1/reservations").with(asUser()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", org.hamcrest.Matchers.hasSize(2)))
                .andExpect(
                        header().string(HttpHeaders.CACHE_CONTROL, org.hamcrest.Matchers.containsString("no-store")));
    }

    @Test
    @DisplayName("there is not a single piece of passenger data in the cache")
    void nothingSensitiveEndsUpInTheCache() throws Exception {
        String id = createReservation();
        mockMvc.perform(get("/v1/reservations/{id}", id).with(asUser())).andExpect(status().isOk());
        mockMvc.perform(get("/v1/reservations").with(asUser())).andExpect(status().isOk());

        // What is stored is scalar by construction: the version is an integer
        // and the total, a long. It is verified from the outside anyway,
        // because it is the constraint that cannot break without anyone
        // noticing.
        assertThat(context.getBean("reservationVersionCacheStore", CacheStore.class)
                        .get("rsv:ver:" + id))
                .hasValueSatisfying(value -> assertThat(value).matches("\\d+"));
    }

    private String createReservation() throws Exception {
        MvcResult created = mockMvc.perform(post("/v1/reservations")
                        .with(asUser())
                        .header(IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody(departure)))
                .andExpect(status().isCreated())
                .andReturn();
        return objectMapper
                .readTree(created.getResponse().getContentAsString())
                .get("id")
                .asText();
    }

    /**
     * Token of the owner of the reservations in this test.
     *
     * <p>The endpoints of this test (Actuator included) require
     * authentication: the cache contract verified here only exists on the
     * other side of the security chain.
     */
    private static RequestPostProcessor asUser() {
        return request -> {
            request.addHeader(HttpHeaders.AUTHORIZATION, SecurityTestSupport.bearer(TestFixtures.owner()));
            return request;
        };
    }

    private static String createBody(Instant departure) {
        return """
                {
                  "itinerary": {
                    "price": "1250.50",
                    "currency": "USD",
                    "segments": [
                      {
                        "originAirportCode": "EZE",
                        "destinationAirportCode": "SCL",
                        "airline": "AEROLINEAS ARGENTINAS",
                        "departureAt": "%s"
                      }
                    ]
                  },
                  "passengers": [
                    {
                      "firstName": "Ana",
                      "lastName": "Pérez",
                      "birthDate": "1990-05-20",
                      "documentNumber": "30123456"
                    }
                  ]
                }
                """.formatted(departure);
    }

    private static String updateBody(Instant departure) {
        return """
                {
                  "itinerary": {
                    "price": "1980.00",
                    "currency": "USD",
                    "segments": [
                      {
                        "originAirportCode": "EZE",
                        "destinationAirportCode": "SCL",
                        "airline": "AEROLINEAS ARGENTINAS",
                        "departureAt": "%s"
                      }
                    ]
                  }
                }
                """.formatted(departure);
    }
}
