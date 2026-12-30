package com.twa.reservations.infrastructure.security;

import com.twa.reservations.infrastructure.logging.LogSanitizer;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.MDC;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Gives each request an identifier that appears in all its logs and in its
 * response.
 *
 * <p>It is the cheap half of traceability, and the one that makes the other
 * half usable: the audit says who cancelled a reservation, and the correlation
 * id lets you go from the passenger's complaint (who has the response header)
 * to all the log lines of that exact request, across all instances.
 *
 * <h2>The client's id is accepted, but not trusted</h2>
 * If the request carries one it is reused, so as not to cut the trace that
 * started in the frontend or in the gateway. But it is validated against a
 * strict format before touching anything: the value ends up in the MDC and
 * from there in every log line, so a client that sends line breaks would be
 * writing into our logs. A value that does not match the format is discarded
 * and a new one is generated, without an error: it is not the request's fault
 * and there is nothing the client can fix.
 */
public class CorrelationIdFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-Correlation-Id";

    /** MDC key. The audit adapter and the log pattern read it. */
    public static final String MDC_KEY = "correlationId";

    /** MDC key with the client IP, for the audit. */
    public static final String MDC_CLIENT_IP = "clientIp";

    /**
     * MDC key with the requester's pseudonym. {@code JwtActorConverter}
     * <b>writes</b> it when the security chain resolves the identity; it is
     * cleared here because this is the outermost filter and the only one that
     * always runs, including the 401 path.
     */
    public static final String MDC_ACTOR_REF = "actorRef";

    /** Alphanumeric, hyphen and underscore. Covers UUID, ULID and the gateways' ids. */
    private static final Pattern ACCEPTED = Pattern.compile("[A-Za-z0-9_-]{8,64}");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String correlationId = acceptedOrNew(request.getHeader(HEADER));
        MDC.put(MDC_KEY, correlationId);
        MDC.put(MDC_CLIENT_IP, LogSanitizer.sanitize(request.getRemoteAddr(), 45));
        response.setHeader(HEADER, correlationId);
        try {
            chain.doFilter(request, response);
        } finally {
            // Without this, with a thread pool the id leaks to the next
            // request that takes that thread and the trace ends up lying.
            MDC.remove(MDC_KEY);
            MDC.remove(MDC_CLIENT_IP);
            MDC.remove(MDC_ACTOR_REF);
        }
    }

    private static String acceptedOrNew(String claimed) {
        return claimed != null && ACCEPTED.matcher(claimed).matches()
                ? claimed
                : UUID.randomUUID().toString();
    }
}
