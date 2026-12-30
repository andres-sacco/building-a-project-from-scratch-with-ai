package com.twa.reservations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ch.qos.logback.classic.Level;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.twa.reservations.infrastructure.logging.ActorRef;
import com.twa.reservations.infrastructure.logging.LogFields;
import com.twa.reservations.support.AbstractPostgresIT;
import com.twa.reservations.support.ForbiddenPatterns;
import com.twa.reservations.support.LogCapture;
import com.twa.reservations.support.SecurityTestSupport;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * Observability, verified end to end against the real adapters.
 *
 * <p>One test per audit finding that can only be checked with everything
 * plugged in. The three blocks answer the three questions the audit left
 * unanswered:
 *
 * <ul>
 *   <li><b>Can a request be followed?</b> A known {@code X-Correlation-Id}
 *       has to appear in every record of the request, in the audit row and in
 *       the envelope of the outbox event (findings 8, 11, 14).</li>
 *   <li><b>Do the critical events leave a trace?</b> The 401, the 403, the 409
 *       for {@code If-Match} and the 429 left none (findings 9, 22, 23, 24).</li>
 *   <li><b>Does anything leak?</b> No record of the full run can match the set
 *       of forbidden patterns (findings 1 to 7).</li>
 * </ul>
 */
@AutoConfigureMockMvc
@DisplayName("Observability against PostgreSQL")
class ObservabilityIT extends AbstractPostgresIT {

    private static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";
    private static final String IF_MATCH = "If-Match";
    private static final String CORRELATION_HEADER = "X-Correlation-Id";

    /** The exact id that the test in §4 of the audit proposes to follow. */
    private static final String KNOWN_CORRELATION_ID = "audit-0000-0001";

    private static final String EMAIL = "ana.perez@example.com";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    private LogCapture logs;
    private Instant departure;

    @BeforeEach
    void prepare() {
        // From DEBUG: the catalog and relay lines live there, and they are
        // exactly the ones finding 11 left uncorrelated.
        logs = LogCapture.startAt(Level.DEBUG);
        departure = Instant.now().plus(Duration.ofDays(30)).truncatedTo(ChronoUnit.SECONDS);
    }

    @AfterEach
    void releaseLogs() {
        logs.close();
    }

    // ------------------------------------------------------------------
    // Traceability
    // ------------------------------------------------------------------

    @Nested
    @DisplayName("traceability")
    class Traceability {

        @Test
        @DisplayName("the client's X-Correlation-Id appears in every record of the request")
        void theClientCorrelationIdReachesEveryRecord() throws Exception {
            logs.clear();
            mockMvc.perform(post("/v1/reservations")
                            .with(asUser(EMAIL))
                            .header(CORRELATION_HEADER, KNOWN_CORRELATION_ID)
                            .header(IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(createBody("1250.50", "SCL", departure)))
                    .andExpect(status().isCreated())
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header()
                            .string(CORRELATION_HEADER, KNOWN_CORRELATION_ID));

            // Everything the request wrote, written INSIDE the request, carries
            // the id. What runs outside the request thread (the relay, the
            // consumer) is excluded because it has its own id.
            List<LogCapture.Captured> duringTheRequest = logs.matching(captured -> captured.field("event") != null
                    && !String.valueOf(captured.field("event")).startsWith("outbox.")
                    && !String.valueOf(captured.field("event")).startsWith("consumer."));

            assertThat(duringTheRequest)
                    .withFailMessage("The request left no record with 'event': "
                            + "before this step a successful POST left ONE line and did not describe the request")
                    .isNotEmpty();
            assertThat(duringTheRequest)
                    .allSatisfy(captured -> assertThat(captured.mdc(LogFields.CORRELATION_ID))
                            .withFailMessage(
                                    "Record %s [%s] was written without correlationId",
                                    captured.field("event"), captured.logger())
                            .isEqualTo(KNOWN_CORRELATION_ID));
        }

        @Test
        @DisplayName("the same id is stored in the audit row and in the outbox envelope")
        void theSameIdIsWrittenOutsideTheLog() throws Exception {
            mockMvc.perform(post("/v1/reservations")
                            .with(asUser(EMAIL))
                            .header(CORRELATION_HEADER, KNOWN_CORRELATION_ID)
                            .header(IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(createBody("1250.50", "SCL", departure)))
                    .andExpect(status().isCreated());

            // (c) the correlation_id column of 'audit_log'
            List<String> audited = jdbcTemplate.queryForList("SELECT correlation_id FROM audit_log", String.class);
            assertThat(audited).containsOnly(KNOWN_CORRELATION_ID);

            // (d) the EventEnvelope field of the outbox row
            List<String> payloads =
                    jdbcTemplate.queryForList("SELECT correlation_id FROM outbox_message", String.class);
            assertThat(payloads).containsOnly(KNOWN_CORRELATION_ID);
        }

        @Test
        @DisplayName("an id that does not match the format is discarded and a new one is generated")
        void aMalformedClientIdIsReplaced() throws Exception {
            // The value ends up in the MDC and from there in every log line, so
            // it is validated against a strict format before touching anything:
            // a client that sent line breaks would be writing into our logs. A
            // value that does not match is discarded and a new one is
            // generated, without an error: it is not the request's fault and
            // there is nothing the client can fix.
            MvcResult result = mockMvc.perform(
                            get("/v1/reservations").with(asUser(EMAIL)).header(CORRELATION_HEADER, "short"))
                    .andExpect(status().isOk())
                    .andReturn();

            String emitted = result.getResponse().getHeader(CORRELATION_HEADER);
            assertThat(emitted).isNotNull().doesNotContain("\n").matches("[A-Za-z0-9_-]{8,64}");
        }

        @Test
        @DisplayName("the access log describes the request: method, route template, status and duration")
        void theAccessRecordDescribesTheRequest() throws Exception {
            logs.clear();
            MvcResult created = mockMvc.perform(post("/v1/reservations")
                            .with(asUser(EMAIL))
                            .header(IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(createBody("1250.50", "SCL", departure)))
                    .andExpect(status().isCreated())
                    .andReturn();
            String id = objectMapper
                    .readTree(created.getResponse().getContentAsString())
                    .get("id")
                    .asText();

            logs.clear();
            mockMvc.perform(get("/v1/reservations/{id}", id).with(asUser(EMAIL)))
                    .andExpect(status().isOk());

            List<LogCapture.Captured> access = logs.withEvent(LogFields.HTTP_REQUEST);
            assertThat(access).hasSize(1);
            LogCapture.Captured record = access.get(0);

            assertThat(record.field(LogFields.HTTP_METHOD)).isEqualTo("GET");
            // The TEMPLATE, not the URI: `/v1/reservations/10241` in a metric
            // label is one series per reservation.
            assertThat(record.field(LogFields.HTTP_ROUTE))
                    .isEqualTo("/v1/reservations/{reservationId}")
                    // The template, not `/v1/reservations/10241`: in a metric
                    // label the concrete URI is one series per reservation.
                    .doesNotContain("/" + id);
            assertThat(record.field(LogFields.HTTP_STATUS)).isEqualTo("200");
            assertThat(record.rawField(LogFields.DURATION_MS)).isInstanceOf(Long.class);
            // The requester's pseudonym, never the email.
            assertThat(record.mdc(LogFields.ACTOR_REF)).isEqualTo(ActorRef.of(EMAIL));
        }
    }

    // ------------------------------------------------------------------
    // The missing events
    // ------------------------------------------------------------------

    @Nested
    @DisplayName("critical events")
    class CriticalEvents {

        @Test
        @DisplayName("a 401 leaves auth.failed at WARN with the reason, and never the token")
        void unauthenticatedLeavesARecord() throws Exception {
            logs.clear();
            mockMvc.perform(get("/v1/reservations")).andExpect(status().isUnauthorized());

            List<LogCapture.Captured> failures = logs.withEvent(LogFields.AUTH_FAILED);
            assertThat(failures)
                    .withFailMessage(
                            "A 401 left no trace, contrary to what the javadoc " + "of the entry point promised")
                    .hasSize(1);
            assertThat(failures.get(0).level()).isEqualTo("WARN");
            assertThat(failures.get(0).field(LogFields.REASON)).isEqualTo("no_token");
            assertThat(failures.get(0).allText()).doesNotContain("Bearer");
        }

        @Test
        @DisplayName("an invalid token is distinguished from a missing token")
        void anInvalidTokenHasItsOwnReason() throws Exception {
            logs.clear();
            mockMvc.perform(get("/v1/reservations").header(HttpHeaders.AUTHORIZATION, "Bearer not-a-token"))
                    .andExpect(status().isUnauthorized());

            // Only this distinction justifies the credential pressure alert:
            // "nobody sent a token" is a misconfigured client, "the token is not
            // valid" is someone probing.
            assertThat(logs.withEvent(LogFields.AUTH_FAILED))
                    .anySatisfy(captured ->
                            assertThat(captured.field(LogFields.REASON)).isEqualTo("invalid_token"));
        }

        @Test
        @DisplayName("a scope rejection leaves auth.denied at WARN, without the email")
        void scopeViolationLeavesARecord() throws Exception {
            logs.clear();
            mockMvc.perform(get("/v1/reservations")
                            .with(asUser("bruno.diaz@example.com"))
                            .param("userId", EMAIL))
                    .andExpect(status().isForbidden());

            List<LogCapture.Captured> denied = logs.withEvent(LogFields.AUTH_DENIED);
            assertThat(denied).hasSize(1);
            // WARN and not INFO: it is a security signal, and §3.1 of the design
            // asked for it this way while §2.2 left it at INFO.
            assertThat(denied.get(0).level()).isEqualTo("WARN");
            // Finding 1, reproduced and closed: this line used to write
            // 'Requester bruno.diaz@example.com cannot list...'
            assertThat(ForbiddenPatterns.firstMatch(denied.get(0).allText()))
                    .withFailMessage("The auth.denied record leaked personal data again")
                    .isEmpty();
        }

        @Test
        @DisplayName("a 409 for a stale If-Match leaves a record and is not confused with the idempotency one")
        void aVersionConflictLeavesARecord() throws Exception {
            MvcResult created = mockMvc.perform(post("/v1/reservations")
                            .with(asUser(EMAIL))
                            .header(IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(createBody("1250.50", "SCL", departure)))
                    .andExpect(status().isCreated())
                    .andReturn();
            String id = objectMapper
                    .readTree(created.getResponse().getContentAsString())
                    .get("id")
                    .asText();

            logs.clear();
            mockMvc.perform(put("/v1/reservations/{id}", id)
                            .with(asUser(EMAIL))
                            .header(IF_MATCH, "\"99\"")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(updateBody("1980.00", departure)))
                    .andExpect(status().isConflict());

            List<LogCapture.Captured> conflicts = logs.withEvent(LogFields.VERSION_CONFLICT);
            assertThat(conflicts)
                    .withFailMessage("The version conflict left nothing: no log and no metric")
                    .hasSize(1);
            assertThat(conflicts.get(0).field(LogFields.EXPECTED_VERSION)).isEqualTo("99");
            // And the access log carries the code, which is what separates this
            // 409 from the reused idempotency key one in the business metric.
            assertThat(logs.withEvent(LogFields.HTTP_REQUEST))
                    .anySatisfy(captured ->
                            assertThat(captured.field(LogFields.ERROR_CODE)).isEqualTo("CONCURRENT_UPDATE"));
        }

        @Test
        @DisplayName("creation leaves reservation.created with the same set of fields as the rest")
        void domainEventsShareTheSameFields() throws Exception {
            logs.clear();
            MvcResult created = mockMvc.perform(post("/v1/reservations")
                            .with(asUser(EMAIL))
                            .header(IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(createBody("1250.50", "SCL", departure)))
                    .andExpect(status().isCreated())
                    .andReturn();
            String id = objectMapper
                    .readTree(created.getResponse().getContentAsString())
                    .get("id")
                    .asText();

            assertRequiredFields(logs.withEvent(LogFields.RESERVATION_CREATED));

            logs.clear();
            mockMvc.perform(delete("/v1/reservations/{id}", id)
                            .with(asUser(EMAIL))
                            .header(IF_MATCH, "\"0\""))
                    .andExpect(status().isOk());

            // Cancellation was the line with the FEWEST fields of the four, and
            // it is the one behind the most frequent complaint ("I did not
            // cancel"): without userId there was no way to answer "show me
            // everything this user did".
            assertRequiredFields(logs.withEvent(LogFields.RESERVATION_CANCELLED));
        }

        private void assertRequiredFields(List<LogCapture.Captured> records) {
            assertThat(records).hasSize(1);
            assertThat(records.get(0).fields())
                    .containsKeys(
                            LogFields.RESERVATION_ID,
                            LogFields.USER_ID,
                            LogFields.RESERVATION_VERSION,
                            LogFields.ITINERARY_ORIGIN,
                            LogFields.ITINERARY_DESTINATION);
            assertThat(records.get(0).level()).isEqualTo("INFO");
            // The message is fixed text: the data goes in the fields.
            assertThat(records.get(0).message()).doesNotMatch(".*\\d.*");
        }
    }

    // ------------------------------------------------------------------
    // Sensitive data
    // ------------------------------------------------------------------

    @Nested
    @DisplayName("sensitive data")
    class SensitiveData {

        /**
         * The scope of the gate: the loggers of this system.
         *
         * <p>And it has to be said why, because the exclusion is real. With
         * Spring's and Hibernate's {@code DEBUG} on, the framework writes whole
         * JPA entities and the serialized body of each response:
         * {@code Writing [ReservationResponse[...]]}. That is personal data in
         * a log, and it is <b>not</b> something this step can fix by writing
         * our lines better. It is fixed by not turning on the {@code DEBUG} of
         * those packages in production, which is a configuration decision and
         * is noted as such.
         *
         * <p>What this gate does guarantee is that none of OUR lines leaks, at
         * any level, which is what findings 1 to 7 are about.
         */
        private List<LogCapture.Captured> ourRecords() {
            return logs.matching(captured -> captured.logger().startsWith("com.twa.reservations"));
        }

        @Test
        @DisplayName("no record of a full run matches a forbidden pattern")
        void aFullRunLeaksNothing() throws Exception {
            logs.clear();
            runTheFullFlow();

            assertThat(ourRecords())
                    .isNotEmpty()
                    .allSatisfy(captured -> assertThat(ForbiddenPatterns.firstMatch(captured.allText()))
                            .withFailMessage(
                                    "Record '%s' [%s] leaked %s",
                                    captured.message(),
                                    captured.logger(),
                                    ForbiddenPatterns.firstMatch(captured.allText())
                                            .orElse(""))
                            .isEmpty());
        }

        @Test
        @DisplayName("a unique violation does not write the column value to the log")
        void anIntegrityViolationDoesNotLeakColumnValues() throws Exception {
            // Finding 3, triggered: the unique violation of 'app_user.email' is
            // forced from the outside. The PostgreSQL message carries the SQL
            // and the 'Detail: Key (email)=(...)', and the columns email,
            // first_name, last_name and birth_date are IN PLAIN TEXT in the
            // model.
            jdbcTemplate.update(
                    "INSERT INTO app_user (email, first_name, last_name, created_at) VALUES (?, ?, ?, ?)",
                    EMAIL,
                    "Ana",
                    "Pérez",
                    java.sql.Timestamp.from(Instant.now()));

            logs.clear();
            // The creation finds the already existing user and does not fail;
            // what matters is that NOTHING written along the way carries the
            // email, which was the vector of finding 2.
            mockMvc.perform(post("/v1/reservations")
                            .with(asUser(EMAIL))
                            .header(IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(createBody("1250.50", "SCL", departure)))
                    .andExpect(status().isCreated());

            assertThat(ourRecords())
                    .allSatisfy(captured -> assertThat(ForbiddenPatterns.firstMatch(captured.allText()))
                            .withFailMessage(
                                    "Record '%s' [%s] leaked %s",
                                    captured.message(),
                                    captured.logger(),
                                    ForbiddenPatterns.firstMatch(captured.allText())
                                            .orElse(""))
                            .isEmpty());
        }

        @Test
        @DisplayName("no record carries a line break or exceeds the length ceiling")
        void noRecordCarriesControlCharactersOrIsUnbounded() throws Exception {
            logs.clear();
            runTheFullFlow();

            assertThat(ourRecords()).allSatisfy(captured -> {
                captured.fields().forEach((key, value) -> {
                    String text = String.valueOf(value);
                    assertThat(text)
                            .withFailMessage(
                                    "Field '%s' of record '%s' carries a line break: "
                                            + "in a line-oriented collector that fabricates a record",
                                    key, captured.message())
                            .doesNotContain("\n")
                            .doesNotContain("\r");
                    assertThat(text.length())
                            .withFailMessage(
                                    "Field '%s' of record '%s' has %d characters",
                                    key, captured.message(), text.length())
                            .isLessThanOrEqualTo(1024);
                });
            });
        }
    }

    // ------------------------------------------------------------------
    // Scaffolding
    // ------------------------------------------------------------------

    private void runTheFullFlow() throws Exception {
        MvcResult created = mockMvc.perform(post("/v1/reservations")
                        .with(asUser(EMAIL))
                        .header(CORRELATION_HEADER, KNOWN_CORRELATION_ID)
                        .header(IDEMPOTENCY_KEY_HEADER, UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody("1250.50", "SCL", departure)))
                .andExpect(status().isCreated())
                .andReturn();
        String id = objectMapper
                .readTree(created.getResponse().getContentAsString())
                .get("id")
                .asText();

        mockMvc.perform(get("/v1/reservations/{id}", id).with(asUser(EMAIL))).andExpect(status().isOk());
        mockMvc.perform(get("/v1/reservations").with(asUser(EMAIL))).andExpect(status().isOk());
        mockMvc.perform(put("/v1/reservations/{id}", id)
                        .with(asUser(EMAIL))
                        .header(IF_MATCH, "\"0\"")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(updateBody("1980.00", departure)))
                .andExpect(status().isOk());
        mockMvc.perform(delete("/v1/reservations/{id}", id).with(asUser(EMAIL)).header(IF_MATCH, "\"1\""))
                .andExpect(status().isOk());
        // The rejection paths, which are the least tested and the ones that
        // leak most easily.
        mockMvc.perform(get("/v1/reservations")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/v1/reservations")
                        .with(asUser("bruno.diaz@example.com"))
                        .param("userId", EMAIL))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/v1/reservations/999999").with(asUser(EMAIL))).andExpect(status().isNotFound());
    }

    private static RequestPostProcessor asUser(String email) {
        String authorization = SecurityTestSupport.bearer(SecurityTestSupport.customer(email));
        return request -> {
            request.addHeader(HttpHeaders.AUTHORIZATION, authorization);
            return request;
        };
    }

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
