package com.twa.reservations.infrastructure.adapter.in.rest;

import com.twa.reservations.infrastructure.cache.CircuitBreakingCacheStore;
import com.twa.reservations.infrastructure.observability.BusinessMetrics;
import com.twa.reservations.infrastructure.resilience.Degradation;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Objects;
import java.util.Set;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;

/**
 * Emits {@code X-Degraded} when the response was built with some data that
 * did not come from the source.
 *
 * <p>It is the piece that makes degradation auditable from the outside.
 * Before, the only trace that a reservation had been created with the catalog
 * down was a server-side {@code log.warn}: a frontend could not warn about
 * "outdated catalog data" and an integration test could not assert that the
 * <em>stale</em> data had been used. A degraded response that cannot be told
 * apart from a healthy one is the reason provider outages are discovered
 * through a complaint.
 *
 * <p>The header is written before the response is committed, and the mark is
 * always cleared: with a thread pool, a mark that outlives the request lies to
 * the next one.
 *
 * <p>It sits outside the security chain, like the correlation id filter: a
 * {@code 503} because the catalog is down must also carry the mark.
 *
 * <h2>And it counts once per response</h2>
 * In the {@code finally} it increments {@code reservations.requests.degraded},
 * which is <b>not</b> {@code reservations.degraded.responses}. The latter
 * counts events: a {@code POST} with three cities served from the grace window
 * increments it three times, and with that you cannot tell what percentage of
 * responses came out degraded. This one counts responses, and this filter is
 * the only place in the system where the deduplicated list of dependencies and
 * the end of the request exist at the same time.
 */
public class DegradationHeaderFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-Degraded";

    /** Same route that the access log writes: the panel and the log match without translation. */
    private static final String UNMATCHED = "unmatched";

    private final BusinessMetrics metrics;

    public DegradationHeaderFilter(BusinessMetrics metrics) {
        this.metrics = Objects.requireNonNull(metrics, "The business metrics are required");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Degradation.clear();
        // The header is written at the moment the degradation happens and not
        // at the end of the request: by the time this filter gets control
        // back, the body may already be written and the response committed,
        // and a header set there does not go out.
        Degradation.bind(sources -> {
            if (!response.isCommitted()) {
                response.setHeader(HEADER, String.join(",", sources));
            }
        });
        try {
            chain.doFilter(request, response);
        } finally {
            countDegradedResponse(request);
            Degradation.clear();
            // The degraded cache warning is one per request: here it is reset
            // for the next one, just as the degradation mark is cleared.
            CircuitBreakingCacheStore.resetWarningScope();
        }
    }

    private void countDegradedResponse(HttpServletRequest request) {
        Set<String> sources = Degradation.sources();
        if (sources.isEmpty()) {
            return;
        }
        // The handler template and not the URI: in a tag, the concrete URI is
        // one series per reservation.
        Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        String route = pattern instanceof String template && !template.isBlank() ? template : UNMATCHED;
        for (String dependency : sources) {
            metrics.recordDegradedResponse(dependency, route);
        }
    }
}
