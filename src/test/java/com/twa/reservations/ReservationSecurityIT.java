package com.twa.reservations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.twa.reservations.domain.access.Actor;
import com.twa.reservations.domain.model.Email;
import com.twa.reservations.support.AbstractPostgresIT;
import com.twa.reservations.support.SecurityTestSupport;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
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
 * Per-resource authorization, end to end and against PostgreSQL.
 *
 * <p>The slice tests check that the adapter translates correctly and that the
 * use case decides correctly, with everything else mocked. This one tests what
 * only exists when everything is plugged in: that a really signed token is
 * validated, that the identity coming out of its claims is the one that reaches
 * the use case, that someone else's reservation cannot be reached with real
 * data in the database, and that the attempt is written to the audit table
 * within the same transaction.
 *
 * <p>It is the test that had to be written: the happy path still working says
 * nothing about whether improper access is closed.
 */
@AutoConfigureMockMvc
@DisplayName("Reservation authorization against PostgreSQL")
class ReservationSecurityIT extends AbstractPostgresIT {

    private static final String OWNER = "ana.perez@example.com";
    private static final String STRANGER = "bruno.diaz@example.com";
    private static final String SUPPORT = "support@twa.example";

    private static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    private Instant departure;

    @BeforeEach
    void prepare() {
        departure = Instant.now().plus(Duration.ofDays(30)).truncatedTo(ChronoUnit.SECONDS);
    }

    // ------------------------------------------------------------------
    // T-02 / T-05: someone else's reservation can be neither seen nor touched
    // ------------------------------------------------------------------

    @Test
    @DisplayName("someone else's reservation answers 404 in the three operations, same as a nonexistent one")
    void aForeignReservationIsUnreachable() throws Exception {
        String id = createReservationAs(OWNER);

        // Someone else's...
        mockMvc.perform(get("/v1/reservations/{id}", id).with(asUser(STRANGER)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESERVATION_NOT_FOUND"));
        mockMvc.perform(put("/v1/reservations/{id}", id)
                        .with(asUser(STRANGER))
                        .header(HttpHeaders.IF_MATCH, "\"0\"")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody(departure)))
                .andExpect(status().isNotFound());
        mockMvc.perform(delete("/v1/reservations/{id}", id)
                        .with(asUser(STRANGER))
                        .header(HttpHeaders.IF_MATCH, "\"0\""))
                .andExpect(status().isNotFound());

        // ...and one that does not exist. Byte for byte the same response
        // except for the identifier: it is what makes walking the ids reveal
        // nothing.
        mockMvc.perform(get("/v1/reservations/999999").with(asUser(STRANGER)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESERVATION_NOT_FOUND"));

        // And nothing was written: the reservation is still at its original version.
        mockMvc.perform(get("/v1/reservations/{id}", id).with(asUser(OWNER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"));
    }

    @Test
    @DisplayName("enumerating identifiers with another token does not return a single piece of passenger data")
    void enumerationYieldsNothing() throws Exception {
        createReservationAs(OWNER);
        createReservationAs(OWNER, departure.plus(Duration.ofDays(1)));
        createReservationAs(OWNER, departure.plus(Duration.ofDays(2)));

        for (long id = 1; id <= 5; id++) {
            mockMvc.perform(get("/v1/reservations/{id}", id).with(asUser(STRANGER)))
                    .andExpect(status().isNotFound());
        }
    }

    @Test
    @DisplayName("backoffice does reach someone else's reservation, and it is audited")
    void backofficeReachesForeignReservations() throws Exception {
        String id = createReservationAs(OWNER);

        mockMvc.perform(get("/v1/reservations/{id}", id).with(asBackoffice()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(OWNER));

        mockMvc.perform(delete("/v1/reservations/{id}", id).with(asBackoffice()).header(HttpHeaders.IF_MATCH, "\"0\""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        Map<String, Object> audit =
                jdbcTemplate.queryForMap("SELECT actor, action, outcome, resource_id, resource_version FROM audit_log "
                        + "WHERE action = 'RESERVATION_CANCELLED'");
        assertThat(audit)
                .containsEntry("actor", SUPPORT)
                .containsEntry("outcome", "ALLOWED")
                .containsEntry("resource_id", id)
                .containsEntry("resource_version", 1);
    }

    // ------------------------------------------------------------------
    // T-03: the list is scoped to the owner
    // ------------------------------------------------------------------

    @Test
    @DisplayName("the list without a filter returns only your own, not the whole database")
    void theListingIsScopedToTheCaller() throws Exception {
        createReservationAs(OWNER);
        createReservationAs(STRANGER, departure.plus(Duration.ofDays(3)));

        assertThat(countRows("reservation")).isEqualTo(2L);

        mockMvc.perform(get("/v1/reservations").with(asUser(OWNER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page.totalElements").value(1))
                .andExpect(jsonPath("$.items[0].userId").value(OWNER));
    }

    @Test
    @DisplayName("requesting another user's list answers 403")
    void listingSomeoneElseIsForbidden() throws Exception {
        createReservationAs(OWNER);

        mockMvc.perform(get("/v1/reservations").with(asUser(STRANGER)).param("userId", OWNER))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    @Test
    @DisplayName("backoffice can list anyone's")
    void backofficeCanListSomeoneElse() throws Exception {
        createReservationAs(OWNER);

        mockMvc.perform(get("/v1/reservations").with(asBackoffice()).param("userId", OWNER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page.totalElements").value(1));
    }

    // ------------------------------------------------------------------
    // T-16: the idempotency key belongs to the user
    // ------------------------------------------------------------------

    @Test
    @DisplayName("a leaked idempotency key does not return its owner's reservation")
    void aLeakedIdempotencyKeyIsUseless() throws Exception {
        String key = UUID.randomUUID().toString();

        MvcResult original = mockMvc.perform(post("/v1/reservations")
                        .with(asUser(OWNER))
                        .header(IDEMPOTENCY_KEY_HEADER, key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody(departure)))
                .andExpect(status().isCreated())
                .andReturn();

        // The attacker resends the key they found in an access log. Before,
        // this answered 200 with the owner's full reservation, passenger
        // documents included. Now it creates their own.
        MvcResult attempt = mockMvc.perform(post("/v1/reservations")
                        .with(asUser(STRANGER))
                        .header(IDEMPOTENCY_KEY_HEADER, key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody(departure)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.userId").value(STRANGER))
                .andReturn();

        assertThat(idOf(attempt)).isNotEqualTo(idOf(original));
        assertThat(countRows("reservation")).isEqualTo(2L);
    }

    @Test
    @DisplayName("idempotency still works within the same user")
    void idempotencyStillWorksForTheSameUser() throws Exception {
        String key = UUID.randomUUID().toString();

        mockMvc.perform(post("/v1/reservations")
                        .with(asUser(OWNER))
                        .header(IDEMPOTENCY_KEY_HEADER, key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody(departure)))
                .andExpect(status().isCreated());
        mockMvc.perform(post("/v1/reservations")
                        .with(asUser(OWNER))
                        .header(IDEMPOTENCY_KEY_HEADER, key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody(departure)))
                .andExpect(status().isOk());

        assertThat(countRows("reservation")).isEqualTo(1L);
    }

    // ------------------------------------------------------------------
    // T-06 / T-21: the passenger data
    // ------------------------------------------------------------------

    @Test
    @DisplayName("sending someone else's document does not return their data: the response reflects what was sent")
    void theDocumentIsNoLongerAnOracle() throws Exception {
        // The victim books with their document and their real data.
        createReservationAs(OWNER);

        // The attacker sends the SAME document with made-up data. Before, the
        // 201 response returned the victim's real first name, last name and
        // birth date, because the adapter reused their row.
        mockMvc.perform(post("/v1/reservations")
                        .with(asUser(STRANGER))
                        .header(IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody(departure.plus(Duration.ofDays(1)), "Madeup", "1970-01-01")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.passengers[0].firstName").value("Madeup"))
                .andExpect(jsonPath("$.passengers[0].birthDate").value("1970-01-01"));

        // And the victim's reservation stayed intact: the attacker could not
        // impose their data on it either.
        mockMvc.perform(get("/v1/reservations").with(asUser(OWNER)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].passengers[0].firstName").value("Ana"))
                .andExpect(jsonPath("$.items[0].passengers[0].birthDate").value("1990-05-20"));
    }

    @Test
    @DisplayName("the document is not stored in plain text in the database")
    void documentsAreEncryptedAtRest() throws Exception {
        createReservationAs(OWNER);

        List<String> stored = jdbcTemplate.queryForList("SELECT document_number FROM passenger", String.class);

        assertThat(stored)
                .singleElement()
                .satisfies(value -> assertThat(value).startsWith("v1:").doesNotContain("30123456"));
    }

    // ------------------------------------------------------------------
    // T-01: the credential
    // ------------------------------------------------------------------

    @Test
    @DisplayName("no token, an expired token or one signed by someone else: 401")
    void rejectsInvalidCredentials() throws Exception {
        mockMvc.perform(get("/v1/reservations"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));

        mockMvc.perform(get("/v1/reservations")
                        .header(HttpHeaders.AUTHORIZATION, SecurityTestSupport.expiredBearer(customer(OWNER))))
                .andExpect(status().isUnauthorized());

        // Signed with another key, and asking for backoffice: if the signature
        // were not verified, the token roles would be a privilege request form.
        mockMvc.perform(get("/v1/reservations")
                        .header(HttpHeaders.AUTHORIZATION, SecurityTestSupport.forgedBearer(customer(OWNER))))
                .andExpect(status().isUnauthorized());
    }

    // ------------------------------------------------------------------
    // T-11: audit
    // ------------------------------------------------------------------

    @Test
    @DisplayName("the attempt on someone else's reservation is audited even though the response is 404")
    void auditsDeniedAttempts() throws Exception {
        String id = createReservationAs(OWNER);

        mockMvc.perform(get("/v1/reservations/{id}", id).with(asUser(STRANGER))).andExpect(status().isNotFound());

        Map<String, Object> audit = jdbcTemplate.queryForMap(
                "SELECT actor, action, outcome, resource_id, correlation_id, client_ip FROM audit_log "
                        + "WHERE action = 'RESERVATION_ACCESS_DENIED'");

        assertThat(audit)
                .containsEntry("actor", STRANGER)
                .containsEntry("outcome", "DENIED")
                .containsEntry("resource_id", id);
        assertThat((String) audit.get("correlation_id"))
                .as("it lets you go from this line to all the logs of that request")
                .isNotBlank();
        assertThat((String) audit.get("client_ip")).isNotBlank();
    }

    @Test
    @DisplayName("creation and cancellation are audited with the actor and the resulting version")
    void auditsWrites() throws Exception {
        String id = createReservationAs(OWNER);

        mockMvc.perform(delete("/v1/reservations/{id}", id).with(asUser(OWNER)).header(HttpHeaders.IF_MATCH, "\"0\""))
                .andExpect(status().isOk());

        assertThat(countAudit("RESERVATION_CREATED")).isEqualTo(1L);
        assertThat(countAudit("RESERVATION_CANCELLED")).isEqualTo(1L);
        assertThat(countAudit("RESERVATION_ACCESS_DENIED")).isZero();
    }

    @Test
    @DisplayName("reading your own reservation does not generate an audit row: it would be one row per GET")
    void doesNotAuditSuccessfulReads() throws Exception {
        String id = createReservationAs(OWNER);
        long before = countAudit("RESERVATION_CREATED");

        mockMvc.perform(get("/v1/reservations/{id}", id).with(asUser(OWNER))).andExpect(status().isOk());

        assertThat(countRows("audit_log")).isEqualTo(before);
    }

    @Test
    @DisplayName("the audit trail is append-only: the database refuses to update or delete it")
    void theAuditTrailIsAppendOnly() throws Exception {
        createReservationAs(OWNER);

        // A record the application can rewrite proves nothing: whoever
        // compromises it erases their trace. A DROP TRIGGER (which is DDL, and
        // stays in the engine logs) is needed to be able to touch a line.
        assertThatThrownBy(() -> jdbcTemplate.update("UPDATE audit_log SET actor = 'other'"))
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbcTemplate.update("DELETE FROM audit_log")).hasMessageContaining("append-only");
    }

    // ------------------------------------------------------------------
    // Utilities
    // ------------------------------------------------------------------

    private String createReservationAs(String email) throws Exception {
        return createReservationAs(email, departure);
    }

    private String createReservationAs(String email, Instant departureAt) throws Exception {
        MvcResult result = mockMvc.perform(post("/v1/reservations")
                        .with(asUser(email))
                        .header(IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody(departureAt)))
                .andExpect(status().isCreated())
                .andReturn();
        return idOf(result);
    }

    private String idOf(MvcResult result) throws Exception {
        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        return body.get("id").asText();
    }

    private static Actor customer(String email) {
        return SecurityTestSupport.customer(email);
    }

    private static RequestPostProcessor asUser(String email) {
        return bearer(SecurityTestSupport.bearer(customer(email)));
    }

    private static RequestPostProcessor asBackoffice() {
        return bearer(SecurityTestSupport.bearer(Actor.backoffice(Email.of(SUPPORT), "Support", "Reservations")));
    }

    private static RequestPostProcessor bearer(String authorization) {
        return request -> {
            request.addHeader(HttpHeaders.AUTHORIZATION, authorization);
            return request;
        };
    }

    private static String createBody(Instant departureAt) {
        return createBody(departureAt, "Ana", "1990-05-20");
    }

    private static String createBody(Instant departureAt, String firstName, String birthDate) {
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
                      "firstName": "%s",
                      "lastName": "Pérez",
                      "birthDate": "%s",
                      "documentNumber": "30123456"
                    }
                  ]
                }
                """.formatted(departureAt, firstName, birthDate);
    }

    private static String updateBody(Instant departureAt) {
        return """
                {
                  "itinerary": {
                    "price": "1980.00",
                    "currency": "USD",
                    "segments": [
                      {
                        "originAirportCode": "EZE",
                        "destinationAirportCode": "MAD",
                        "airline": "IBERIA",
                        "departureAt": "%s"
                      }
                    ]
                  }
                }
                """.formatted(departureAt);
    }
}
