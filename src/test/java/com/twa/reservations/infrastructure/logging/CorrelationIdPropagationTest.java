package com.twa.reservations.infrastructure.logging;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;

/**
 * Finding 14: the correlation id did not leave the process.
 */
@DisplayName("Correlation id propagation to the catalog")
class CorrelationIdPropagationTest {

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    @DisplayName("the outgoing call carries the request's X-Correlation-Id")
    void theOutgoingCallCarriesTheHeader() throws IOException {
        MDC.put(LogFields.CORRELATION_ID, "audit-0000-0001");
        MockClientHttpRequest request = new MockClientHttpRequest(HttpMethod.GET, URI.create("/city/EZE"));

        CorrelationIdPropagation.interceptor()
                .intercept(request, new byte[0], (req, body) -> new MockClientHttpResponse(new byte[0], HttpStatus.OK));

        assertThat(request.getHeaders().getFirst(CorrelationIdPropagation.HEADER))
                .isEqualTo("audit-0000-0001");
    }

    @Test
    @DisplayName("without an id in the MDC, none is made up")
    void withoutAnIdNoHeaderIsForged() throws IOException {
        // A header with a value made up here would point to a request that
        // does not exist, and a trace that lies is worse than one that breaks.
        MDC.clear();
        MockClientHttpRequest request = new MockClientHttpRequest(HttpMethod.GET, URI.create("/city/EZE"));

        CorrelationIdPropagation.interceptor()
                .intercept(request, new byte[0], (req, body) -> new MockClientHttpResponse(new byte[0], HttpStatus.OK));

        assertThat(request.getHeaders().getFirst(CorrelationIdPropagation.HEADER))
                .isNull();
    }

    @Test
    @DisplayName("the outgoing header is the same as the incoming one: there is a single id along the whole path")
    void theHeaderNameMatchesTheInboundOne() {
        // If the names diverged, the neighboring system would store the id in
        // a different field and pivoting between the two logs would no longer
        // be direct, which is all this propagation buys.
        assertThat(CorrelationIdPropagation.HEADER)
                .isEqualTo(com.twa.reservations.infrastructure.security.CorrelationIdFilter.HEADER);
    }
}
