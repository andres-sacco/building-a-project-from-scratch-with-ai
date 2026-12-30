package com.twa.reservations.infrastructure.observability;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * The metrics catalog is a contract, and this is what keeps it aligned with the
 * code.
 *
 * <h2>Why it exists</h2>
 * Audit finding 17: §4.1 of the design said
 * {@code reservations.messaging.consumed{type, outcome}} and the code published
 * {@code result}; it said {@code reservations.catalog.retries} had no tags and
 * the code tagged it with four values. A metrics catalog that does not match
 * the code is worse than none: you find out on the day of the incident, while
 * writing the query, when the panel comes back empty.
 *
 * <p>The table lives <b>here</b> and not in the document, and that is the
 * decision: a document drifts silently, a test fails the build.
 */
@DisplayName("Metrics catalog")
class MetricsCatalogTest {

    private MeterRegistry registry;
    private BusinessMetrics business;
    private SecurityMetrics security;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        business = new BusinessMetrics(registry);
        security = new SecurityMetrics(registry);
    }

    /**
     * Meter name → EXACT set of tag keys.
     *
     * <p>Exact in both directions: it fails if the code publishes a key this
     * table does not declare, and fails if it declares one the code does not
     * publish.
     */
    private static final Map<String, Set<String>> EXPECTED_TAGS = Map.of(
            BusinessMetrics.OPERATIONS, Set.of("operation", "outcome"),
            BusinessMetrics.REQUESTS_DEGRADED, Set.of("dependency", "route"),
            SecurityMetrics.AUTH_FAILURES, Set.of("reason"),
            SecurityMetrics.RATE_LIMITED, Set.of("method", "route"),
            SecurityMetrics.QUOTA_REGISTRY_RESET, Set.of());

    @Test
    @DisplayName("every meter publishes exactly the tag keys the catalog declares")
    void everyMeterPublishesTheDeclaredTagKeys() {
        business.recordRequest("POST", "/v1/reservations", 201, null, false);
        business.recordDegradedResponse("api-catalog", "/v1/reservations");
        security.authFailure("invalid_token");
        security.rateLimited("POST", "/v1/reservations");
        security.quotaRegistryReset();

        Map<String, Set<String>> published = registry.getMeters().stream()
                .collect(Collectors.toMap(
                        meter -> meter.getId().getName(),
                        meter -> meter.getId().getTags().stream()
                                .map(io.micrometer.core.instrument.Tag::getKey)
                                .collect(Collectors.toSet()),
                        (first, second) -> first));

        assertThat(published)
                .withFailMessage(
                        "The code publishes meters the catalog does not declare, or the other way around.%n"
                                + "  published: %s%n  declared: %s",
                        published.keySet(), EXPECTED_TAGS.keySet())
                .containsOnlyKeys(EXPECTED_TAGS.keySet().toArray(String[]::new));
        EXPECTED_TAGS.forEach((name, tags) -> assertThat(published.get(name))
                .withFailMessage(
                        "The meter '%s' publishes %s and the catalog declares %s", name, published.get(name), tags)
                .isEqualTo(tags));
    }

    @Test
    @DisplayName("no tag carries a reservation id, a user id or a concrete URI")
    void noUnboundedTagValues() {
        // The §4.4 rule: a tag can only take values from a set enumerated in
        // the code. If you have to look at the database to know which values
        // it can take, it is not a tag.
        for (int i = 1; i <= 200; i++) {
            business.recordRequest("GET", "/v1/reservations/" + i, 200, null, false);
            business.recordDegradedResponse("api-catalog", "/v1/reservations/" + i);
        }

        // The route already arrives as a template from the filter; what is
        // checked here is that a value that is NOT a template does not turn
        // into 200 series: `operation` falls back to 'other' and the counter is
        // not even created.
        assertThat(registry.find(BusinessMetrics.OPERATIONS).counters())
                .withFailMessage("A concrete URI created a series: that is one series per reservation")
                .isEmpty();
    }

    @ParameterizedTest(name = "{0} {1} → operation={2}")
    @CsvSource({
        "POST,   /v1/reservations,                                create",
        "GET,    /v1/reservations,                                list",
        "GET,    /v1/reservations/{reservationId},                get",
        "PUT,    /v1/reservations/{reservationId},                modify",
        "DELETE, /v1/reservations/{reservationId},                cancel",
        "POST,   /v1/reservations/{reservationId}/confirmation,   confirm",
        "GET,    /swagger-ui.html,                                other",
        "GET,    unmatched,                                       other",
    })
    @DisplayName("the six business routes map to an operation, and nothing else enters the counter")
    void routesMapToBoundedOperations(String method, String route, String operation) {
        assertThat(BusinessMetrics.operationOf(method, route)).isEqualTo(operation);
        assertThat(BusinessMetrics.OPERATIONS_VOCABULARY).contains(operation);
    }

    @ParameterizedTest(name = "status {0} with code {1} → outcome={2}")
    @CsvSource(
            nullValues = "-",
            value = {
                "201, -,                        ok",
                "200, -,                        ok",
                "409, CONCURRENT_UPDATE,        conflict",
                "409, IDEMPOTENCY_KEY_REUSED,   duplicate",
                "404, RESERVATION_NOT_FOUND,    not_found",
                "403, FORBIDDEN,                denied",
                "401, UNAUTHENTICATED,          denied",
                "429, RATE_LIMIT_EXCEEDED,      throttled",
                "400, VALIDATION_ERROR,         rejected",
                "503, AIRPORT_CATALOG_UNAVAILABLE, unavailable",
                "503, DATABASE_UNAVAILABLE,     unavailable",
                "500, AIRPORT_CATALOG_ERROR,    error",
                "500, INTERNAL_ERROR,           error",
            })
    @DisplayName(
            "the two 409s and the two 503s are told apart by error code, which is what http.server.requests does not do")
    void outcomeSeparatesTheTwoCausesOfTheSameStatus(int status, String errorCode, String outcome) {
        assertThat(BusinessMetrics.outcomeOf(status, errorCode, false)).isEqualTo(outcome);
        assertThat(BusinessMetrics.OUTCOME_VOCABULARY).contains(outcome);
    }

    @Test
    @DisplayName("a degraded response is told apart from a healthy one even though both are 201")
    void aDegradedResponseHasItsOwnOutcome() {
        assertThat(BusinessMetrics.outcomeOf(201, null, true)).isEqualTo("degraded");
        assertThat(BusinessMetrics.outcomeOf(201, null, false)).isEqualTo("ok");
    }

    @Test
    @DisplayName("the reason for an authentication failure comes from a closed enum")
    void authFailureReasonIsBounded() {
        // Without this, the attacker would choose the tag. And the token NEVER
        // gets in: a JWT fragment in a tag is a credential replicated to a
        // system that also keeps it for weeks.
        security.authFailure("eyJhbGciOiJIUzI1NiJ9.payload.signature");

        List<String> reasons = registry.find(SecurityMetrics.AUTH_FAILURES).counters().stream()
                .map(counter -> counter.getId().getTag("reason"))
                .toList();
        assertThat(reasons)
                .allSatisfy(reason -> assertThat(SecurityMetrics.REASONS).contains(reason));
        assertThat(reasons).noneMatch(reason -> reason.contains("eyJ"));
    }
}
