package com.twa.reservations.infrastructure.logging;

import com.twa.reservations.infrastructure.observability.BusinessMetrics;
import com.twa.reservations.infrastructure.resilience.Degradation;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.slf4j.spi.LoggingEventBuilder;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;

/**
 * One line per request: {@code event=http.request}.
 *
 * <h2>The hole it plugs</h2>
 * Before this filter, a full startup plus 15 API tests produced <b>zero</b>
 * lines describing an HTTP request. A 401, a 403, a 404, a 409, a 429 and a
 * 304 left absolutely no trace: there was no way to know the request had
 * existed. A successful {@code POST} left a single line ("Reservation
 * created") that said neither the route, nor the status, nor how long it took,
 * nor who made it.
 *
 * <p>It is also the precondition for three records the audit asked for
 * separately: the authentication failure, the quota rejection and the version
 * conflict are one more field in a line that only now exists.
 *
 * <h2>Where it goes in the chain, and why it matters</h2>
 * After {@code CorrelationIdFilter} (so that the line carries the id) and
 * <b>wrapping</b> {@code DegradationHeaderFilter}: when this filter gets
 * control back, {@code Degradation.sources()} is already complete and the
 * {@code degraded} field really says whether the response went out with stale
 * data. The other way around, the field would always come out empty.
 *
 * <p>It is registered with {@code DispatcherType.ERROR} in addition to
 * {@code REQUEST}: without it, a parsing 400 from the container or a 404 with
 * no handler goes through {@code /error} and leaves no line (finding 13 of the
 * audit).
 *
 * <h2>The route is the template, not the URI</h2>
 * {@code /v1/reservations/{reservationId}} and not
 * {@code /v1/reservations/10241}. In the log the concrete URI would be
 * tolerable; the template is mandatory in the metric tag, and having the same
 * value on both sides is what lets you go from the panel to the log without
 * translating.
 *
 * <h2>Level</h2>
 * {@code INFO} for everything the system answered as it should, including the
 * 4xx (a 404 and a 409 are the API doing its job) and {@code ERROR} for the
 * 5xx, which are an effect the user lost. The criterion is the one in section
 * 2 of the design: who has to do something?
 */
public class RequestLogFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(RequestLogFilter.class);

    /**
     * Attribute where the {@code @RestControllerAdvice} leaves the error code
     * of the response.
     *
     * <p>It is what separates a 409 caused by an outdated {@code If-Match}
     * (the system working) from a 409 caused by a reused idempotency key,
     * which is a broken contract on the integrator's side.
     * {@code http.server.requests} does not tell the two apart, and that is
     * why the justification in section 2.2 of the design pointed to a metric
     * that was not enough.
     */
    public static final String ERROR_CODE_ATTRIBUTE = RequestLogFilter.class.getName() + ".errorCode";

    /** Route written when no handler claimed the request. */
    private static final String UNMATCHED = "unmatched";

    private final BusinessMetrics metrics;

    public RequestLogFilter(BusinessMetrics metrics) {
        this.metrics = Objects.requireNonNull(metrics, "The business metrics are required");
    }

    /**
     * Actuator is left out.
     *
     * <p>They are the orchestrator's probes every 10 s per instance and the
     * collector's scrape every 15 s: ~17,000 lines per day saying the process
     * is still alive. Besides, they come in through port 9090, which is
     * another context.
     */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path != null && path.startsWith("/actuator");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        long startedAt = System.nanoTime();
        try {
            chain.doFilter(request, response);
        } finally {
            record(request, response, (System.nanoTime() - startedAt) / 1_000_000L);
        }
    }

    private void record(HttpServletRequest request, HttpServletResponse response, long durationMs) {
        int status = response.getStatus();
        String route = routeOf(request);
        String method = request.getMethod();
        String errorCode = errorCodeOf(request);
        Set<String> degraded = Degradation.sources();

        // The `actorRef` is already in the MDC: `JwtActorConverter` put it
        // there when the security chain resolved the identity. This filter
        // does NOT set it, and not for elegance: it runs outside the security
        // chain, so by the time it gets control back the SecurityContext is
        // already cleared and `SecurityContextHolder` returns the anonymous
        // one.
        LoggingEventBuilder event = status >= 500 ? log.atError() : log.atInfo();
        event.addKeyValue(LogFields.EVENT, LogFields.HTTP_REQUEST)
                .addKeyValue(LogFields.HTTP_METHOD, method)
                .addKeyValue(LogFields.HTTP_ROUTE, route)
                .addKeyValue(LogFields.HTTP_STATUS, status)
                .addKeyValue(LogFields.DURATION_MS, durationMs);
        // The IP as an explicit field, and only here. It is in the MDC (the
        // audit adapter reads it from there) but the encoder excludes it from
        // `<mdc/>`: it is personal data, and on every line it is the same data
        // multiplied by the volume of the log. Here it is included, because it
        // is the only identifier used to investigate abuse and to defend a
        // rejection.
        String clientIp = MDC.get(LogFields.CLIENT_IP);
        if (clientIp != null) {
            event.addKeyValue(LogFields.CLIENT_IP, clientIp);
        }
        if (errorCode != null) {
            event.addKeyValue(LogFields.ERROR_CODE, errorCode);
        }
        if (!degraded.isEmpty()) {
            event.addKeyValue(LogFields.DEGRADED, degraded);
        }
        // Fixed `message`: the data goes in the fields. Being able to change
        // the wording without breaking a query is half the reason the schema
        // exists.
        event.log("Request served");

        metrics.recordRequest(method, route, status, errorCode, !degraded.isEmpty());
    }

    /**
     * The {@code HandlerMapping} template, which is six business values.
     *
     * <p>When there is no handler (a route that does not exist, a 401 cut off
     * by security before the dispatcher) the attribute is not there. A
     * sentinel is written and <b>not</b> the URI: the URI of a request nobody
     * claimed is chosen by the attacker, and from there it would go straight
     * into a metric tag.
     */
    private static String routeOf(HttpServletRequest request) {
        Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        return pattern instanceof String template && !template.isBlank() ? template : UNMATCHED;
    }

    private static String errorCodeOf(HttpServletRequest request) {
        Object code = request.getAttribute(ERROR_CODE_ATTRIBUTE);
        return code instanceof String text && !text.isBlank() ? text : null;
    }
}
