package com.twa.reservations.infrastructure.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.twa.reservations.infrastructure.adapter.in.rest.dto.ApiErrorCode;
import com.twa.reservations.infrastructure.logging.LogFields;
import com.twa.reservations.infrastructure.logging.RequestLogFilter;
import com.twa.reservations.infrastructure.observability.SecurityMetrics;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Request quota per identity, with a fixed window.
 *
 * <h2>What it bounds</h2>
 * The connection pool has 20 connections and a {@code connection-timeout} of
 * 3 seconds: a few hundred concurrent listings with a high {@code OFFSET}
 * exhaust it and return 500 to everyone. Creation is worse, because each one
 * can fire up to 20 queries in series against the external catalog, with a
 * worst case of ~6.5 s each. The quota turns "one client can take the service
 * down" into "one client runs out of quota".
 *
 * <h2>Why writes have a separate, smaller quota</h2>
 * A read is a query; a creation is a transaction, N outgoing calls and a new
 * row in the user master data. With a single quota you would have to choose
 * between a number so high that it does not protect against creations or so
 * low that it bothers the legitimate reads of a screen that refreshes.
 *
 * <h2>What this filter is not</h2>
 * It is not the system's rate limiting: that goes in the gateway, where the
 * request is rejected before spending a thread and where there is a single
 * count for all the instances. Here each instance keeps its own, so with N
 * instances the effective quota is N times the configured one. It exists
 * anyway because it is the last line: the day the gateway goes down, gets
 * misconfigured or someone reaches the port from inside the network, this is
 * still there.
 *
 * <h2>Fixed window and not token bucket</h2>
 * A fixed window allows twice the quota at the boundary between two windows.
 * That is accepted: the goal is to cut sustained abuse (a scraper walking ids
 * for minutes), not to smooth bursts, and the cost of a per-key structure that
 * also has to be purged is not justified for the last line of defense.
 */
public class RateLimitFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(RateLimitFilter.class);

    /** Bound of the counter map: it is process memory, and the attacker fills it. */
    private static final int MAX_TRACKED_CLIENTS = 50_000;

    private static final String ANONYMOUS = "ip:";

    private final SecurityProperties.RateLimit properties;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final SecurityMetrics metrics;

    private final Map<String, Window> windows = new ConcurrentHashMap<>();

    public RateLimitFilter(
            SecurityProperties.RateLimit properties, ObjectMapper objectMapper, Clock clock, SecurityMetrics metrics) {
        this.properties = Objects.requireNonNull(properties);
        this.objectMapper = Objects.requireNonNull(objectMapper);
        this.clock = Objects.requireNonNull(clock);
        this.metrics = Objects.requireNonNull(metrics, "The security metrics are required");
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !properties.isEnabled();
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        boolean write = isWrite(request.getMethod());
        int quota = write ? properties.writes() : properties.reads();
        String key = (write ? "w|" : "r|") + clientKey(request);

        long remaining = consume(key, quota);
        response.setHeader("X-RateLimit-Limit", String.valueOf(quota));
        response.setHeader("X-RateLimit-Remaining", String.valueOf(Math.max(remaining, 0)));

        if (remaining < 0) {
            reject(request, response);
            return;
        }
        chain.doFilter(request, response);
    }

    private static boolean isWrite(String method) {
        return !HttpMethod.GET.matches(method)
                && !HttpMethod.HEAD.matches(method)
                && !HttpMethod.OPTIONS.matches(method);
    }

    /**
     * The key is the identity if the request is authenticated, and the IP if
     * not.
     *
     * <p>Identity before IP because it is what really bounds abuse: a fleet of
     * IPs is cheap, a fleet of identities issued by the IdP is not. The IP
     * stays as the safety net for everything that arrives without a token,
     * which is what starts hitting once authentication is in place.
     */
    private static String clientKey(HttpServletRequest request) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication instanceof ActorAuthenticationToken actor) {
            return "sub:" + actor.getName();
        }
        return ANONYMOUS + request.getRemoteAddr();
    }

    /** @return remaining quota; negative if it was exceeded */
    private long consume(String key, int quota) {
        long now = clock.millis();
        long windowMillis = properties.window().toMillis();
        long currentWindow = now / windowMillis;

        if (windows.size() > MAX_TRACKED_CLIENTS) {
            // The map is filled by whoever attacks from many IPs: if it grows
            // too much it is discarded entirely. The ongoing count of the
            // legitimate clients is lost (at most it gives them a free
            // window) and the process is not lost.
            // With its own counter: each reset gives a free window to all the
            // legitimate clients, and without a metric the only signal was
            // this lone WARN in the middle of an attack, which is when nobody
            // reads it.
            metrics.quotaRegistryReset();
            log.atWarn()
                    .addKeyValue(LogFields.EVENT, "rate.registry_reset")
                    .addKeyValue("tracked", MAX_TRACKED_CLIENTS)
                    .log("The limit of tracked quota clients was exceeded: the registry is reset");
            windows.clear();
        }

        Window window = windows.compute(
                key,
                (ignored, current) ->
                        current == null || current.window != currentWindow ? new Window(currentWindow) : current);
        return quota - window.count.incrementAndGet();
    }

    private void reject(HttpServletRequest request, HttpServletResponse response) throws IOException {
        long retryAfter = Math.max(
                1,
                Duration.ofMillis(properties.window().toMillis()
                                - clock.millis() % properties.window().toMillis())
                        .toSeconds());

        // Still without the identity, and now without the raw URI either: it
        // is a high-volume log during an abuse and the abuse itself chooses
        // what gets written. What changes is that the pivot to the client now
        // exists: the clientIp is in the MDC from CorrelationIdFilter and the
        // correlationId ties this line to the access line of the same
        // request.
        String route = routeOf(request);
        metrics.rateLimited(request.getMethod(), route);
        request.setAttribute(RequestLogFilter.ERROR_CODE_ATTRIBUTE, ApiErrorCode.RATE_LIMIT_EXCEEDED.name());
        log.atWarn()
                .addKeyValue(LogFields.EVENT, LogFields.RATE_LIMITED)
                .addKeyValue(LogFields.HTTP_METHOD, request.getMethod())
                .addKeyValue(LogFields.HTTP_ROUTE, route)
                .addKeyValue(LogFields.HTTP_STATUS, HttpStatus.TOO_MANY_REQUESTS.value())
                .addKeyValue("retryAfterSeconds", retryAfter)
                .log("Request quota exceeded");

        ProblemDetail problem = ProblemDetail.forStatusAndDetail(
                HttpStatus.TOO_MANY_REQUESTS,
                "The request quota was exceeded. Retry in %d second(s).".formatted(retryAfter));
        problem.setType(ApiErrorCode.RATE_LIMIT_EXCEEDED.type());
        problem.setTitle(ApiErrorCode.RATE_LIMIT_EXCEEDED.title());
        problem.setProperty("code", ApiErrorCode.RATE_LIMIT_EXCEEDED.name());
        problem.setInstance(URI.create(request.getRequestURI()));

        response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfter));
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store, private");
        objectMapper.writeValue(response.getOutputStream(), problem);
    }

    /**
     * The handler template, or a sentinel.
     *
     * <p>This filter runs <b>before</b> the {@code DispatcherServlet}, so the
     * template attribute is not there yet. The two business prefixes are
     * derived by hand and everything else falls into {@code other}: the raw
     * URI cannot go into a tag (the attacker chooses it, which is precisely
     * the case in which this counter increases) and a cardinality bomb that
     * can be triggered from outside is worse than not having the metric.
     */
    private static String routeOf(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri == null || !uri.startsWith("/v1/reservations")) {
            return "other";
        }
        return "/v1/reservations".equals(uri) || "/v1/reservations/".equals(uri)
                ? "/v1/reservations"
                : "/v1/reservations/{reservationId}";
    }

    /** Counter of a window. It is replaced entirely when the window changes. */
    private static final class Window {

        private final long window;
        private final AtomicLong count = new AtomicLong();

        private Window(long window) {
            this.window = window;
        }
    }
}
