package com.twa.reservations.infrastructure.logging;

import org.slf4j.MDC;
import org.springframework.http.client.ClientHttpRequestInterceptor;

/**
 * The correlation id leaves the process.
 *
 * <h2>Finding 14</h2>
 * The catalog's {@code RestClient} carried {@code baseUrl}, timeouts,
 * {@code Accept} and the API key, and no propagation interceptor: the trace
 * was cut at the edge. Today the {@code api-catalog} is a third-party
 * container that ignores the header, so the cost is future and not current,
 * and that is exactly why it is worth adding now: the day the catalog is a
 * service of ours, the trace continues on its own without touching a line of
 * this code.
 *
 * <h2>The other header is added by the instrumentation</h2>
 * The W3C {@code traceparent} is injected by Micrometer Tracing on the same
 * {@code RestClient.Builder}, which is why the catalog client is built by
 * cloning the autoconfigured builder and not from scratch. The two
 * identifiers coexist and neither replaces the other: the
 * {@code correlationId} is in 100% of the requests and the {@code traceId}
 * only in the sampled ones.
 *
 * <h2>Where the value comes from</h2>
 * From the MDC, which in the fan-out is populated thanks to the
 * {@code ContextSnapshot} of {@code BudgetedCityCatalogFanout}. Without that
 * fix, this interceptor would find nothing right in the calls that matter: the
 * eight that a {@code POST} with a layover fires in parallel on virtual
 * threads.
 */
public final class CorrelationIdPropagation {

    /** Same name as the inbound header: there is a single id along the whole path. */
    public static final String HEADER = "X-Correlation-Id";

    private CorrelationIdPropagation() {}

    public static ClientHttpRequestInterceptor interceptor() {
        return (request, body, execution) -> {
            String correlationId = MDC.get(LogFields.CORRELATION_ID);
            if (correlationId != null && !correlationId.isBlank()) {
                request.getHeaders().set(HEADER, correlationId);
            }
            // Without an id, none is invented: a header with a value made up
            // here would point to a request that does not exist, and a trace
            // that lies is worse than one that is cut.
            return execution.execute(request, body);
        };
    }
}
