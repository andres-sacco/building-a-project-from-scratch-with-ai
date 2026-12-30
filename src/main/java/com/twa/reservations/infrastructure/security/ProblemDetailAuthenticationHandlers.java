package com.twa.reservations.infrastructure.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.twa.reservations.infrastructure.adapter.in.rest.dto.ApiErrorCode;
import com.twa.reservations.infrastructure.logging.LogFields;
import com.twa.reservations.infrastructure.logging.RequestLogFilter;
import com.twa.reservations.infrastructure.observability.SecurityMetrics;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.access.AccessDeniedHandler;

/**
 * 401 and 403 responses with the same body as the rest of the API.
 *
 * <p>Without this, Spring Security cuts the request before it reaches the
 * {@code @RestControllerAdvice} and returns its own response: a 401 with an
 * empty body or a 403 with the container's HTML error. For a client that
 * already coded against {@code application/problem+json} with a stable
 * {@code code} field, those are two new error formats that show up only in
 * the failure cases, which are precisely the least tested ones on the other
 * side.
 *
 * <h2>What they say and what they do not</h2>
 * The detail is generic on purpose. It does not say whether the token
 * expired, whether the signature does not validate, whether the issuer is not
 * the expected one or whether a claim is missing: each of those distinctions
 * tells whoever is probing tokens exactly what to fix. The real reason stays
 * on the server side, in the log.
 *
 * <h2>And now that promise is kept</h2>
 * The javadoc above said "in the log" and no line was written: the only trace
 * of a rejected token was a {@code DEBUG} from {@code JwtActorConverter}, off
 * in production. A stolen-credential campaign against the API was, literally,
 * invisible. Now each rejection leaves a {@code WARN} with
 * {@code event=auth.failed} and a counter with the reason.
 *
 * <p>What does <b>not</b> go into the log is the token, nor the {@code kid},
 * nor its first characters: a token in a log is a valid credential replicated
 * to an indexed system. The {@code reason} is a three-value enum and the
 * {@code clientIp} is already in the MDC from {@code CorrelationIdFilter},
 * which is what gets blocked at the edge. That is enough for the alert and for
 * the action the alert calls for.
 */
public final class ProblemDetailAuthenticationHandlers {

    private static final Logger log = LoggerFactory.getLogger(ProblemDetailAuthenticationHandlers.class);

    private static final String BEARER_CHALLENGE = "Bearer realm=\"reservations\"";

    private ProblemDetailAuthenticationHandlers() {}

    /** 401: there is no credential, or the one there is not valid. */
    public static AuthenticationEntryPoint entryPoint(ObjectMapper objectMapper, SecurityMetrics metrics) {
        Objects.requireNonNull(objectMapper, "The ObjectMapper is required");
        Objects.requireNonNull(metrics, "The security metrics are required");
        return (request, response, exception) -> {
            // Two reasons and not one: "nobody sent a token" is a
            // misconfigured client or a scan, and "the token is not valid" is
            // someone who has something and is trying it. Only the second
            // one justifies the credential-pressure alert.
            String reason = request.getHeader(HttpHeaders.AUTHORIZATION) == null ? "no_token" : "invalid_token";
            metrics.authFailure(reason);
            log.atWarn()
                    .addKeyValue(LogFields.EVENT, LogFields.AUTH_FAILED)
                    .addKeyValue(LogFields.REASON, reason)
                    .addKeyValue(LogFields.HTTP_METHOD, request.getMethod())
                    .addKeyValue(LogFields.HTTP_STATUS, HttpStatus.UNAUTHORIZED.value())
                    .log("Request rejected because of a missing or invalid credential");

            response.setHeader(HttpHeaders.WWW_AUTHENTICATE, BEARER_CHALLENGE);
            write(
                    objectMapper,
                    request,
                    response,
                    HttpStatus.UNAUTHORIZED,
                    ApiErrorCode.UNAUTHENTICATED,
                    "The request requires a valid Bearer token.");
        };
    }

    /** 403: the credential is valid, but it is not enough for this operation. */
    public static AccessDeniedHandler accessDeniedHandler(ObjectMapper objectMapper, SecurityMetrics metrics) {
        Objects.requireNonNull(objectMapper, "The ObjectMapper is required");
        Objects.requireNonNull(metrics, "The security metrics are required");
        return (request, response, exception) -> {
            metrics.authFailure("forbidden");
            // WARN and not INFO: "attempt to access someone else's resource"
            // is a security signal and has to be in the WARN-per-minute
            // panel, not mixed with the business facts. Section 2.2 of the
            // design left it at INFO and section 3.1 asked for WARN; it is
            // resolved in favor of section 3.1, which is the one that applies
            // the "who has to do something?" criterion.
            log.atWarn()
                    .addKeyValue(LogFields.EVENT, LogFields.AUTH_DENIED)
                    .addKeyValue(LogFields.REASON, "insufficient_scope")
                    .addKeyValue(LogFields.HTTP_METHOD, request.getMethod())
                    .addKeyValue(LogFields.HTTP_STATUS, HttpStatus.FORBIDDEN.value())
                    .log("Request rejected because of permissions");

            write(
                    objectMapper,
                    request,
                    response,
                    HttpStatus.FORBIDDEN,
                    ApiErrorCode.FORBIDDEN,
                    "The requester is not allowed to perform this operation.");
        };
    }

    private static void write(
            ObjectMapper objectMapper,
            HttpServletRequest request,
            HttpServletResponse response,
            HttpStatus status,
            ApiErrorCode code,
            String detail)
            throws IOException {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(code.type());
        problem.setTitle(code.title());
        problem.setProperty("code", code.name());
        problem.setInstance(URI.create(request.getRequestURI()));

        // The access log runs outside the security chain and does not see
        // this exception: without this attribute, its line would come out
        // with the status set and without the error code, and the business
        // metric could not tell a 'denied' from any other 4xx.
        request.setAttribute(RequestLogFilter.ERROR_CODE_ATTRIBUTE, code.name());

        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        // An error body from an authenticated endpoint is not stored anywhere.
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store, private");
        objectMapper.writeValue(response.getOutputStream(), problem);
    }
}
