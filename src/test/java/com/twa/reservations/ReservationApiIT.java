package com.twa.reservations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.twa.reservations.domain.access.Actor;
import com.twa.reservations.domain.model.Email;
import com.twa.reservations.support.AbstractPostgresIT;
import com.twa.reservations.support.SecurityTestSupport;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Date;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * Full flow over HTTP against the real adapters.
 *
 * <p>It is the test that closes the loop: the controller slice tests the
 * contract with mocked ports, and here the same contract runs against
 * PostgreSQL with the Flyway schema. Without this, exactly the parts that only
 * exist when everything is plugged in would be left untested: that the
 * {@code ETag} returned by one operation works for the next one, that the
 * retry with the same key does not duplicate rows and that the list query
 * (with its filters and its sort order) is valid SQL.
 */
@AutoConfigureMockMvc
@DisplayName("Reservations API against PostgreSQL")
class ReservationApiIT extends AbstractPostgresIT {

    private static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";
    private static final String IF_MATCH = "If-Match";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    private static final String EMAIL = "ana.perez@example.com";

    private Instant departure;

    @BeforeEach
    void prepare() {
        // No user is inserted: the reservation registers it. Before, it had to
        // be loaded by hand here, which was exactly what the API did not allow
        // a real client to do.
        // The application clock is the real one, so the flight has to be
        // really in the future or the domain rejects the reservation.
        departure = Instant.now().plus(Duration.ofDays(30)).truncatedTo(ChronoUnit.SECONDS);
    }

    @Test
    @DisplayName("creates, reads, lists, updates and cancels a reservation end to end")
    void runsTheFullFlowOverHttp() throws Exception {
        // --- creation ---
        MvcResult created = mockMvc.perform(post("/v1/reservations")
                        .with(asUser(EMAIL))
                        .header(IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody("1250.50", "SCL", departure)))
                .andExpect(status().isCreated())
                .andExpect(header().exists("Location"))
                .andExpect(header().string("ETag", "\"0\""))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.itinerary.price.amount").value("1250.50"))
                .andReturn();

        String id = jsonOf(created).get("id").asText();
        assertThat(created.getResponse().getHeader("Location")).isEqualTo("/v1/reservations/" + id);

        // --- read ---
        mockMvc.perform(get("/v1/reservations/{id}", id).with(asUser(EMAIL)))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"0\""))
                .andExpect(jsonPath("$.id").value(id))
                .andExpect(jsonPath("$.userId").value(EMAIL))
                .andExpect(jsonPath("$.itinerary.origin").value("EZE"))
                .andExpect(jsonPath("$.itinerary.destination").value("SCL"))
                .andExpect(jsonPath("$.itinerary.segments[0].position").value(1))
                .andExpect(jsonPath("$.passengers[0].documentNumber").value("30123456"));

        // --- list ---
        mockMvc.perform(get("/v1/reservations")
                        .with(asUser(EMAIL))
                        .param("userId", EMAIL)
                        .param("status", "PENDING"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", org.hamcrest.Matchers.hasSize(1)))
                .andExpect(jsonPath("$.items[0].id").value(id))
                .andExpect(jsonPath("$.page.totalElements").value(1));

        // --- update with the version returned by the read ---
        MvcResult modified = mockMvc.perform(put("/v1/reservations/{id}", id)
                        .with(asUser(EMAIL))
                        .header(IF_MATCH, "\"0\"")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody("1980.00", departure)))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"1\""))
                .andExpect(jsonPath("$.itinerary.destination").value("MAD"))
                .andExpect(jsonPath("$.itinerary.segments", org.hamcrest.Matchers.hasSize(2)))
                .andExpect(jsonPath("$.itinerary.segments[1].position").value(2))
                .andReturn();

        assertThat(jsonOf(modified).get("itinerary").get("price").get("amount").asText())
                .isEqualTo("1980.00");

        // --- cancellation: soft delete, the reservation is still there ---
        mockMvc.perform(delete("/v1/reservations/{id}", id).with(asUser(EMAIL)).header(IF_MATCH, "\"1\""))
                .andExpect(status().isOk())
                .andExpect(header().string("ETag", "\"2\""))
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.cancelledAt").exists());

        mockMvc.perform(get("/v1/reservations/{id}", id).with(asUser(EMAIL)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        assertThat(countRows("reservation")).isEqualTo(1L);
    }

    @Test
    @DisplayName("a retry with the same key returns 200 and does not create a second reservation")
    void isIdempotentOverHttp() throws Exception {
        String key = UUID.randomUUID().toString();
        String body = createBody("1250.50", "SCL", departure);

        MvcResult first = mockMvc.perform(post("/v1/reservations")
                        .with(asUser(EMAIL))
                        .header(IDEMPOTENCY_KEY_HEADER, key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn();

        mockMvc.perform(post("/v1/reservations")
                        .with(asUser(EMAIL))
                        .header(IDEMPOTENCY_KEY_HEADER, key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("Location"))
                .andExpect(jsonPath("$.id").value(jsonOf(first).get("id").asText()));

        assertThat(countRows("reservation")).isEqualTo(1L);
    }

    @Test
    @DisplayName("an update with an old ETag answers 409 and does not write")
    void rejectsStaleETag() throws Exception {
        String id = createReservation();

        mockMvc.perform(put("/v1/reservations/{id}", id)
                        .with(asUser(EMAIL))
                        .header(IF_MATCH, "\"0\"")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody("1980.00", departure)))
                .andExpect(status().isOk());

        mockMvc.perform(put("/v1/reservations/{id}", id)
                        .with(asUser(EMAIL))
                        .header(IF_MATCH, "\"0\"")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody("2500.00", departure)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONCURRENT_UPDATE"));

        mockMvc.perform(get("/v1/reservations/{id}", id).with(asUser(EMAIL)))
                .andExpect(jsonPath("$.itinerary.price.amount").value("1980.00"));
    }

    @Test
    @DisplayName("cancelling twice answers 409")
    void rejectsDoubleCancellation() throws Exception {
        String id = createReservation();

        mockMvc.perform(delete("/v1/reservations/{id}", id).with(asUser(EMAIL)).header(IF_MATCH, "\"0\""))
                .andExpect(status().isOk());

        mockMvc.perform(delete("/v1/reservations/{id}", id).with(asUser(EMAIL)).header(IF_MATCH, "\"1\""))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("RESERVATION_ALREADY_CANCELLED"));
    }

    @Test
    @DisplayName("booking registers the user: there is no need to create it through another endpoint")
    void registersTheUserWhileBooking() throws Exception {
        assertThat(countRows("app_user")).isZero();

        String newEmail = "new.customer@example.com";

        MvcResult created = mockMvc.perform(post("/v1/reservations")
                        .with(asUser(newEmail))
                        .header(IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody("1250.50", "SCL", departure)))
                .andExpect(status().isCreated())
                // The buyer is the one in the token; the body no longer names it.
                .andExpect(jsonPath("$.userId").value(newEmail))
                .andReturn();

        assertThat(jsonOf(created).get("userId").asText()).isEqualTo(newEmail);
        assertThat(countRows("app_user")).isEqualTo(1L);

        // Their own list finds it...
        mockMvc.perform(get("/v1/reservations").with(asUser(newEmail)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page.totalElements").value(1));

        // ...and anyone else's does not: it does not even need to exist.
        mockMvc.perform(get("/v1/reservations").with(asUser("another.person@example.com")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page.totalElements").value(0));
    }

    @Test
    @DisplayName("two reservations with the same email share the user instead of duplicating it")
    void reusesTheUserAcrossBookings() throws Exception {
        String first = createReservation();
        String second = createReservation(departure.plus(Duration.ofDays(5)));

        assertThat(countRows("app_user")).isEqualTo(1L);
        assertThat(userIdOf(first)).isEqualTo(EMAIL);
        assertThat(userIdOf(second)).isEqualTo(EMAIL);
    }

    @Test
    @DisplayName("the scope ignores case: the email is normalized before comparing identities")
    void scopeIgnoresCase() throws Exception {
        // Now this is a security property and not just a filter one: if the
        // comparison between the token email and the parameter email were
        // case-sensitive, a client that sends their own email with different
        // casing would get a 403.
        String email = "case.sensitive@example.com";

        mockMvc.perform(post("/v1/reservations")
                        .with(asUser(email))
                        .header(IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody("1250.50", "SCL", departure)))
                .andExpect(status().isCreated());

        mockMvc.perform(get("/v1/reservations")
                        .with(asUser(email))
                        .param("userId", email.toUpperCase(java.util.Locale.ROOT)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page.totalElements").value(1));
    }

    @Test
    @DisplayName("a userId that is not an email answers 400")
    void rejectsNonEmailUserIdFilter() throws Exception {
        mockMvc.perform(get("/v1/reservations").with(asUser(EMAIL)).param("userId", "77"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.errors[0].field").value("userId"));
    }

    @Test
    @DisplayName("a token with a malformed email is 401 and registers nobody")
    void rejectsMalformedEmailInTheToken() throws Exception {
        // This test used to send the email in the body and expect a validation
        // 400. There is no longer a body that names the buyer: the only
        // possible source is the token, so an invalid email stops being a
        // malformed request and becomes an invalid credential.
        mockMvc.perform(post("/v1/reservations")
                        .header(HttpHeaders.AUTHORIZATION, tokenWithClaims("not-an-email", "Ana", "Pérez"))
                        .header(IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody("1250.50", "SCL", departure)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));

        assertThat(countRows("app_user")).isZero();
        assertThat(countRows("reservation")).isZero();
    }

    @Test
    @DisplayName("an airport outside the catalog answers 400 before touching the database")
    void rejectsUnknownAirport() throws Exception {
        mockMvc.perform(post("/v1/reservations")
                        .with(asUser(EMAIL))
                        .header(IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody("1250.50", "XXX", departure)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("UNKNOWN_AIRPORT"));

        assertThat(countRows("reservation")).isZero();
        assertThat(countRows("itinerary")).isZero();
    }

    @Test
    @DisplayName("a nonexistent reservation answers 404 with the uniform body")
    void returnsNotFound() throws Exception {
        mockMvc.perform(get("/v1/reservations/999999").with(asUser(EMAIL)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESERVATION_NOT_FOUND"))
                .andExpect(jsonPath("$.instance").value("/v1/reservations/999999"));
    }

    @Test
    @DisplayName("the list paginates, sorts by first segment departure and filters by date range")
    void paginatesFiltersAndSorts() throws Exception {
        Instant first = departure;
        Instant second = departure.plus(Duration.ofDays(10));
        Instant third = departure.plus(Duration.ofDays(20));

        String thirdId = createReservation(third);
        String firstId = createReservation(first);
        String secondId = createReservation(second);

        // Sort by ascending departure: the creation order does not matter.
        mockMvc.perform(get("/v1/reservations")
                        .with(asUser(EMAIL))
                        .param("sort", "firstDepartureAt,asc")
                        .param("size", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", org.hamcrest.Matchers.hasSize(2)))
                .andExpect(jsonPath("$.items[0].id").value(firstId))
                .andExpect(jsonPath("$.items[1].id").value(secondId))
                .andExpect(jsonPath("$.page.totalElements").value(3))
                .andExpect(jsonPath("$.page.totalPages").value(2));

        // Second page of the same order.
        mockMvc.perform(get("/v1/reservations")
                        .with(asUser(EMAIL))
                        .param("sort", "firstDepartureAt,asc")
                        .param("size", "2")
                        .param("page", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", org.hamcrest.Matchers.hasSize(1)))
                .andExpect(jsonPath("$.items[0].id").value(thirdId));

        // Range filter: only the middle one.
        mockMvc.perform(get("/v1/reservations")
                        .with(asUser(EMAIL))
                        .param("departureFrom", second.minus(Duration.ofDays(1)).toString())
                        .param("departureTo", second.plus(Duration.ofDays(1)).toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", org.hamcrest.Matchers.hasSize(1)))
                .andExpect(jsonPath("$.items[0].id").value(secondId));

        // A page beyond the end: empty, with the real total, not an error.
        mockMvc.perform(get("/v1/reservations").with(asUser(EMAIL)).param("page", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", org.hamcrest.Matchers.hasSize(0)))
                .andExpect(jsonPath("$.page.totalElements").value(3));
    }

    @Test
    @DisplayName("the list filters by status")
    void filtersByStatus() throws Exception {
        String cancelled = createReservation();
        createReservation(departure.plus(Duration.ofDays(5)));

        mockMvc.perform(delete("/v1/reservations/{id}", cancelled)
                        .with(asUser(EMAIL))
                        .header(IF_MATCH, "\"0\""))
                .andExpect(status().isOk());

        mockMvc.perform(get("/v1/reservations").with(asUser(EMAIL)).param("status", "PENDING"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", org.hamcrest.Matchers.hasSize(1)))
                .andExpect(jsonPath("$.items[0].status").value("PENDING"));

        mockMvc.perform(get("/v1/reservations").with(asUser(EMAIL)).param("status", "CANCELLED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value(cancelled));

        mockMvc.perform(get("/v1/reservations")
                        .with(asUser(EMAIL))
                        .param("status", "PENDING")
                        .param("status", "CANCELLED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page.totalElements").value(2));
    }

    @Test
    @DisplayName("the application generates and publishes the contract it implements, and Swagger UI to explore it")
    void servesTheGeneratedContract() throws Exception {
        // No token, and on purpose. Requiring it here would make the UI
        // unusable: a browser navigation cannot carry an Authorization header,
        // so the 401 would arrive before the screen where you press
        // "Authorize" exists, and the UI fetches the document through XHR
        // without credentials. The T-08 control is the switch (in production
        // these endpoints do not exist), not an authorization rule that also
        // breaks the UI.
        //
        // The document comes from the full context, with all the real
        // controllers: it is what a partner will see, not a test version.
        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.info.title").value("Flight Reservations API"))
                .andExpect(jsonPath("$.paths['/v1/reservations'].post").exists())
                .andExpect(jsonPath("$.paths['/v1/reservations/{reservationId}'].delete")
                        .exists())
                .andExpect(jsonPath("$.components.schemas.Reservation").exists())
                .andExpect(
                        jsonPath("$.components.schemas.Problem.properties.code").exists())
                // The security scheme has to be declared: it is what makes the
                // UI show the "Authorize" button and lets generated clients
                // know that the header has to be sent.
                .andExpect(jsonPath("$.components.securitySchemes.bearerAuth.scheme")
                        .value("bearer"))
                .andExpect(jsonPath("$.paths['/v1/reservations'].post.security[0].bearerAuth")
                        .exists());

        mockMvc.perform(get("/v3/api-docs.yaml"))
                .andExpect(status().isOk())
                .andExpect(result -> assertThat(result.getResponse().getContentAsString())
                        .contains("title: Flight Reservations API")
                        .contains("/v1/reservations/{reservationId}"));

        // The UI loads fully without credentials: the index and the config it fetches through XHR.
        mockMvc.perform(get("/swagger-ui/index.html")).andExpect(status().isOk());
        mockMvc.perform(get("/v3/api-docs/swagger-config")).andExpect(status().isOk());
    }

    @Test
    @DisplayName("but what the UI executes still requires a token")
    void whatTheUiExecutesStillNeedsAToken() throws Exception {
        // It is the half that matters: that the UI is reachable does not open
        // the API. The "Try it out" button hits /v1/** like any other client.
        mockMvc.perform(get("/v1/reservations"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
    }

    // ------------------------------------------------------------------
    // Utilities
    // ------------------------------------------------------------------

    /**
     * Signs a real token with the development key and puts it in the request.
     *
     * <p>Here the already resolved authentication is not injected, as the
     * controller slice does: in the integration test what is being tested is
     * the whole chain (signature, claims, conversion to {@code Actor},
     * per-resource authorization), and skipping the first half would leave
     * uncovered exactly what only exists when everything is plugged in.
     */
    private static RequestPostProcessor asUser(String email) {
        return bearer(SecurityTestSupport.bearer(SecurityTestSupport.customer(email)));
    }

    private static RequestPostProcessor asBackoffice(String email) {
        return bearer(SecurityTestSupport.bearer(Actor.backoffice(Email.of(email), "Support", "Reservations")));
    }

    private static RequestPostProcessor bearer(String authorization) {
        return request -> {
            request.addHeader(HttpHeaders.AUTHORIZATION, authorization);
            return request;
        };
    }

    /** Token signed with arbitrary claims, to test the rejections. */
    private static String tokenWithClaims(String email, String givenName, String familyName) {
        try {
            JWTClaimsSet claims = new JWTClaimsSet.Builder()
                    .subject(email)
                    .claim("email", email)
                    .claim("given_name", givenName)
                    .claim("family_name", familyName)
                    .expirationTime(Date.from(Instant.now().plusSeconds(300)))
                    .build();
            SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
            jwt.sign(new MACSigner(SecurityTestSupport.DEV_SECRET.getBytes(StandardCharsets.UTF_8)));
            return "Bearer " + jwt.serialize();
        } catch (Exception e) {
            throw new IllegalStateException("Could not sign the test token", e);
        }
    }

    private String createReservation() throws Exception {
        return createReservation(departure);
    }

    private String createReservation(Instant departureAt) throws Exception {
        MvcResult result = mockMvc.perform(post("/v1/reservations")
                        .with(asUser(EMAIL))
                        .header(IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody("1250.50", "SCL", departureAt)))
                .andExpect(status().isCreated())
                .andReturn();
        return jsonOf(result).get("id").asText();
    }

    private String userIdOf(String reservationId) throws Exception {
        MvcResult result = mockMvc.perform(
                        get("/v1/reservations/{id}", reservationId).with(asUser(EMAIL)))
                .andExpect(status().isOk())
                .andReturn();
        return jsonOf(result).get("userId").asText();
    }

    private JsonNode jsonOf(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    /** No {@code user} object: the buyer comes from the token. */
    private static String createBody(String price, String destination, Instant departureAt) {
        return """
                {
                  "itinerary": {
                    "price": "%s",
                    "currency": "USD",
                    "segments": [
                      {
                        "originAirportCode": "EZE",
                        "destinationAirportCode": "%s",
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
                """.formatted(price, destination, departureAt);
    }

    private static String updateBody(String price, Instant departureAt) {
        return """
                {
                  "itinerary": {
                    "price": "%s",
                    "currency": "USD",
                    "segments": [
                      {
                        "originAirportCode": "EZE",
                        "destinationAirportCode": "SCL",
                        "airline": "AEROLINEAS ARGENTINAS",
                        "departureAt": "%s"
                      },
                      {
                        "originAirportCode": "SCL",
                        "destinationAirportCode": "MAD",
                        "airline": "IBERIA",
                        "departureAt": "%s"
                      }
                    ]
                  }
                }
                """.formatted(price, departureAt, departureAt.plus(Duration.ofHours(6)));
    }
}
