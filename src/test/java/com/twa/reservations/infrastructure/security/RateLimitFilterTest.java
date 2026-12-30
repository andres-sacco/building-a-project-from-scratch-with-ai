package com.twa.reservations.infrastructure.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.twa.reservations.infrastructure.observability.SecurityMetrics;
import com.twa.reservations.support.MutableClock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.FilterChain;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * The request quota at the edge.
 *
 * <p>It is tested against the filter directly and not through MockMvc: what
 * has to be checked is the count, the window and the key, and that requires
 * controlling the clock.
 */
@DisplayName("Request quota")
class RateLimitFilterTest {

    private static final Instant START = Instant.parse("2026-10-01T12:00:00Z");

    private MutableClock clock;
    private FilterChain chain;
    private RateLimitFilter filter;

    @BeforeEach
    void setUp() {
        clock = MutableClock.at(START);
        chain = mock(FilterChain.class);
        filter = new RateLimitFilter(
                new SecurityProperties.RateLimit(true, Duration.ofMinutes(1), 3, 1),
                new ObjectMapper(),
                clock,
                new SecurityMetrics(new SimpleMeterRegistry()));
        SecurityContextHolder.clearContext();
    }

    private MockHttpServletResponse perform(String method, String ip) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest(method, "/v1/reservations");
        request.setRemoteAddr(ip);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, chain);
        return response;
    }

    @Test
    @DisplayName("lets requests through up to the quota and rejects the next one with 429")
    void rejectsBeyondTheQuota() throws Exception {
        for (int i = 0; i < 3; i++) {
            assertThat(perform("GET", "10.0.0.1").getStatus()).isEqualTo(HttpStatus.OK.value());
        }

        MockHttpServletResponse rejected = perform("GET", "10.0.0.1");

        assertThat(rejected.getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS.value());
        assertThat(rejected.getContentType()).isEqualTo("application/problem+json");
        assertThat(rejected.getContentAsString()).contains("RATE_LIMIT_EXCEEDED");
        assertThat(rejected.getHeader(HttpHeaders.RETRY_AFTER)).isNotNull();
        verify(chain, times(3)).doFilter(any(), any());
    }

    @Test
    @DisplayName("writes have their own, smaller quota: a creation costs much more than a read")
    void writesHaveTheirOwnQuota() throws Exception {
        assertThat(perform("POST", "10.0.0.1").getStatus()).isEqualTo(HttpStatus.OK.value());
        assertThat(perform("POST", "10.0.0.1").getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS.value());

        // And they did not eat up the read quota: they are separate counters.
        assertThat(perform("GET", "10.0.0.1").getStatus()).isEqualTo(HttpStatus.OK.value());
    }

    @Test
    @DisplayName("the window resets: the quota limits sustained abuse, not a one-off burst")
    void theWindowResets() throws Exception {
        for (int i = 0; i < 4; i++) {
            perform("GET", "10.0.0.1");
        }

        clock.advance(Duration.ofMinutes(1));

        assertThat(perform("GET", "10.0.0.1").getStatus()).isEqualTo(HttpStatus.OK.value());
    }

    @Test
    @DisplayName("the quota is per client: one abuser does not deny service to the others")
    void quotasArePerClient() throws Exception {
        for (int i = 0; i < 4; i++) {
            perform("GET", "10.0.0.1");
        }

        assertThat(perform("GET", "10.0.0.2").getStatus()).isEqualTo(HttpStatus.OK.value());
    }

    @Test
    @DisplayName("with an identity, the quota follows the identity and not the IP")
    void countsByIdentityWhenAuthenticated() throws Exception {
        SecurityContextHolder.getContext()
                .setAuthentication(
                        new ActorAuthenticationToken(com.twa.reservations.support.TestFixtures.owner(), null));

        // Same identity from different IPs: a fleet of IPs is cheap, a fleet
        // of identities issued by the IdP is not.
        perform("GET", "10.0.0.1");
        perform("GET", "10.0.0.2");
        perform("GET", "10.0.0.3");

        assertThat(perform("GET", "10.0.0.4").getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS.value());
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("reports the remaining quota so the client can pace itself")
    void publishesTheRemainingQuota() throws Exception {
        assertThat(perform("GET", "10.0.0.1").getHeader("X-RateLimit-Remaining"))
                .isEqualTo("2");
        assertThat(perform("GET", "10.0.0.1").getHeader("X-RateLimit-Remaining"))
                .isEqualTo("1");
    }

    @Test
    @DisplayName("when turned off it counts nothing: the gateway already does it and duplicating it only wastes memory")
    void canBeTurnedOff() throws Exception {
        RateLimitFilter disabled = new RateLimitFilter(
                new SecurityProperties.RateLimit(false, Duration.ofMinutes(1), 1, 1),
                new ObjectMapper(),
                clock,
                new SecurityMetrics(new SimpleMeterRegistry()));

        for (int i = 0; i < 10; i++) {
            MockHttpServletRequest request = new MockHttpServletRequest("GET", "/v1/reservations");
            disabled.doFilter(request, new MockHttpServletResponse(), chain);
        }

        verify(chain, times(10)).doFilter(any(), any());
        verify(chain, never()).doFilter(null, null);
    }
}
