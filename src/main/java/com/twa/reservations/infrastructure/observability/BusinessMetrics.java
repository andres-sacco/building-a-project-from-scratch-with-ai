package com.twa.reservations.infrastructure.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.http.HttpMethod;

/**
 * The metrics of the request path, in business language.
 *
 * <h2>Why {@code http.server.requests} is not enough</h2>
 * The Actuator meter answers "how many 409s were there" and does not answer
 * "how many of those 409s were a stale {@code If-Match} (the system working)
 * and how many a reused idempotency key (a broken contract with the
 * integrator)". They are two different problems, with two different owners,
 * and until now they looked like the same series. The same with the 503: one
 * caused by the catalog being down and another by an exhausted pool call for
 * opposite decisions.
 *
 * <p>Two counters, and the second does not duplicate the first:
 *
 * <ul>
 *   <li>{@code reservations.operations{operation, outcome}}: one per business
 *       request, with the outcome translated to an enum in the code;</li>
 *   <li>{@code reservations.requests.degraded{dependency, route}}: one per
 *       <b>response</b> that went out degraded. It is not
 *       {@code reservations.degraded.responses}, which counts <b>events</b>: a
 *       {@code POST} with three cities served from <i>stale</i> increments
 *       that one three times and this one once. "4% of the responses went out
 *       degraded" is a sentence you can say to product; "there were 1,200
 *       degradations" is not.</li>
 * </ul>
 *
 * <h2>Cardinality</h2>
 * The four tags take values from sets enumerated <b>in this file</b>:
 * {@link #OPERATIONS_BY_ROUTE} has 6 routes, {@code outcome} has 9 values,
 * {@code dependency} comes from {@code Degradation} and is bounded by the
 * dependencies of the system. Nothing that comes from a request goes into a
 * tag: not the reservation id, not the user id, not the concrete URI, not the
 * IATA code (which has ~9,000 possible values chosen by the client). Which city
 * failed is answered by the log, which does carry it.
 */
public class BusinessMetrics {

    public static final String OPERATIONS = "reservations.operations";
    public static final String REQUESTS_DEGRADED = "reservations.requests.degraded";

    /** Business operations. It is the closed set of the {@code operation} tag. */
    public static final Set<String> OPERATIONS_VOCABULARY =
            Set.of("create", "get", "list", "modify", "confirm", "cancel", "other");

    /**
     * Outcomes. It is the closed set of the {@code outcome} tag, and it is what
     * makes the metric worth having: each value leads to a different
     * decision.
     */
    public static final Set<String> OUTCOME_VOCABULARY = Set.of(
            "ok",
            "duplicate",
            "conflict",
            "not_found",
            "denied",
            "rejected",
            "throttled",
            "degraded",
            "unavailable",
            "error");

    /**
     * Route template to operation. The key is the {@code HandlerMapping}
     * template and the method, which is the only thing the filter has at hand
     * and the only thing with bounded cardinality.
     */
    private static final Map<String, String> OPERATIONS_BY_ROUTE = Map.of(
            "POST /v1/reservations", "create",
            "GET /v1/reservations", "list",
            "GET /v1/reservations/{reservationId}", "get",
            "PUT /v1/reservations/{reservationId}", "modify",
            "POST /v1/reservations/{reservationId}/confirmation", "confirm",
            "DELETE /v1/reservations/{reservationId}", "cancel");

    private final MeterRegistry registry;

    public BusinessMetrics(MeterRegistry registry) {
        this.registry = Objects.requireNonNull(registry, "The meter registry is required");
    }

    /**
     * A response of the API.
     *
     * @param errorCode the {@code ApiErrorCode} of the response, if there was
     *                  an error. It is what separates the two causes of the
     *                  same status
     */
    public void recordRequest(String method, String route, int status, String errorCode, boolean degraded) {
        String operation = operationOf(method, route);
        if ("other".equals(operation)) {
            // A request that is not a business one (a route that does not
            // exist, the preflight, the OpenAPI UI) does not go into the
            // operations counter: it would inflate the denominator of the
            // error rate with traffic that is not what the alert measures.
            return;
        }
        Counter.builder(OPERATIONS)
                .tags(Tags.of("operation", operation, "outcome", outcomeOf(status, errorCode, degraded)))
                .description("Business operations by outcome, in the domain vocabulary")
                .register(registry)
                .increment();
    }

    /** A response that went out with data that did not come from the source. */
    public void recordDegradedResponse(String dependency, String route) {
        Counter.builder(REQUESTS_DEGRADED)
                .tags(Tags.of("dependency", dependency, "route", route))
                .description("Responses (not events) served with at least one degraded piece of data")
                .register(registry)
                .increment();
    }

    static String operationOf(String method, String route) {
        if (method == null || route == null) {
            return "other";
        }
        return OPERATIONS_BY_ROUTE.getOrDefault(method.toUpperCase(Locale.ROOT) + " " + route, "other");
    }

    /**
     * Status and error code to business outcome.
     *
     * <p>The order matters: the error code wins over the status, because it is
     * what tells apart the two causes of the same 409 and the two of the same
     * 503.
     */
    static String outcomeOf(int status, String errorCode, boolean degraded) {
        if (errorCode != null) {
            switch (errorCode) {
                case "IDEMPOTENCY_KEY_REUSED" -> {
                    return "duplicate";
                }
                case "CONCURRENT_UPDATE", "RESERVATION_ALREADY_CANCELLED", "RESERVATION_NOT_MODIFIABLE" -> {
                    return "conflict";
                }
                case "RESERVATION_NOT_FOUND", "RESOURCE_NOT_FOUND" -> {
                    return "not_found";
                }
                case "FORBIDDEN", "UNAUTHENTICATED" -> {
                    return "denied";
                }
                case "RATE_LIMIT_EXCEEDED" -> {
                    return "throttled";
                }
                case "AIRPORT_CATALOG_UNAVAILABLE", "DATABASE_UNAVAILABLE" -> {
                    return "unavailable";
                }
                default -> {
                    // Falls through to the status: a VALIDATION_ERROR is
                    // 'rejected' and an AIRPORT_CATALOG_ERROR is 'error', and
                    // both come from there.
                }
            }
        }
        if (status >= 500) {
            return "error";
        }
        if (status == HTTP_TOO_MANY_REQUESTS) {
            return "throttled";
        }
        if (status >= 400) {
            return "rejected";
        }
        return degraded ? "degraded" : "ok";
    }

    private static final int HTTP_TOO_MANY_REQUESTS = 429;

    /** Only so that the contract test's vocabulary is not written by hand twice. */
    public static boolean isWriteMethod(String method) {
        return HttpMethod.POST.matches(method)
                || HttpMethod.PUT.matches(method)
                || HttpMethod.DELETE.matches(method)
                || HttpMethod.PATCH.matches(method);
    }
}
