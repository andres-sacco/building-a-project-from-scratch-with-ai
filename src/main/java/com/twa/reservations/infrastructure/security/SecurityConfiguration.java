package com.twa.reservations.infrastructure.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.twa.reservations.infrastructure.observability.SecurityMetrics;
import java.time.Clock;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.www.BasicAuthenticationFilter;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

/**
 * The security layer of the HTTP edge.
 *
 * <p>It is an adapter, not a cross-cutting layer: it lives in
 * {@code infrastructure.security}, and neither the domain nor the application
 * imports it ({@code HexagonalArchitectureTest} checks it). What it decides
 * here is <b>who can reach an endpoint</b>. What the domain decides is <b>who
 * can see or touch a specific reservation</b>, which is a business rule and
 * that is why it is in {@code ReservationAccessPolicy}.
 *
 * <h2>{@code denyAll()} by default</h2>
 * The last rule of the chain denies everything. It is the difference between a
 * list of what is protected and a list of what is open: with the first, a new
 * endpoint is born unprotected and nobody finds out until someone finds it;
 * with the second, it is born closed and whoever publishes it has to say
 * explicitly for whom.
 *
 * <h2>No session and no CSRF</h2>
 * The state is the token, which travels in a header the browser does not
 * attach on its own. Without a session cookie there is no CSRF to prevent: a
 * form on a hostile site cannot make the browser set an {@code Authorization}
 * it does not have. Disabling CSRF here is correct <em>because</em> there is
 * no session; the day a cookie shows up, it has to be turned back on.
 *
 * <h2>Exposed surface</h2>
 * <ul>
 *   <li><b>Swagger UI and the document</b>: off by default
 *       ({@code springdoc.api-docs.enabled} and
 *       {@code springdoc.swagger-ui.enabled}), so in production they do not
 *       exist. When on, they are served without a token because requiring it
 *       would make them unusable without protecting anything: see
 *       {@link #API_DOCS}.</li>
 *   <li><b>Actuator</b>: it moves to its own management port
 *       ({@code management.server.port}), which is not exposed to the
 *       outside. Only the liveness/readiness probes stay unauthenticated,
 *       because the orchestrator queries them and they say nothing: an
 *       {@code UP} or a {@code DOWN}.</li>
 * </ul>
 */
@Configuration
@EnableWebSecurity
@EnableConfigurationProperties(SecurityProperties.class)
public class SecurityConfiguration {

    private static final Logger log = LoggerFactory.getLogger(SecurityConfiguration.class);

    /** Orchestrator probes. They reveal nothing and have to answer without a credential. */
    private static final String[] PROBES = {"/actuator/health", "/actuator/health/**"};

    /**
     * The endpoint the metrics collector scrapes.
     *
     * <p>It is opened only with
     * {@code reservations.security.metrics-scrape-open=true}, and the default
     * is {@code false}.
     *
     * <h2>Why the property is needed</h2>
     * Section 7.2 of the design takes for granted that Prometheus "reaches
     * port 9090 and that's it". That is not the case: the security chain also
     * covers the management context, so the scrape gets a 401 and the target
     * stays {@code DOWN} (verified against the container of the
     * {@code observability} profile, which is where it was discovered).
     *
     * <p>The alternatives were worse. A token in {@code prometheus.yml} is a
     * long-lived credential written in a repository file, and it also has to
     * be rotated; and opening it unconditionally contradicts the decision this
     * file already made and documented ("making Actuator require a token on
     * the application port is belt and braces").
     *
     * <h2>What you accept by turning it on</h2>
     * {@code /actuator/prometheus} reveals business volumes (how many
     * reservations per minute, what percentage fails) and the real surface of
     * the API, including the endpoints the contract does not document. Turning
     * it on is defensible <b>only</b> while the management port is not
     * exposed, which is the structural mitigation {@code application.yml}
     * already explains. Locally, the port is reached by a container on the
     * Docker network and nothing else.
     */
    private static final String[] METRICS_SCRAPE = {"/actuator/prometheus"};

    /**
     * The contract and its UI.
     *
     * <p>They go without a token, and the reason is that adding one protects
     * nothing: it breaks them. A browser navigation request cannot carry an
     * {@code Authorization} header, so the 401 would arrive <em>before</em> the
     * screen where you press "Authorize" exists; and the UI fetches the
     * document by XHR without a credential, so it would be stuck at "Failed to
     * load API definition". The result would be a UI that cannot be used,
     * which is another way of not having it, but with the false feeling that
     * it is protected.
     *
     * <p>The real control is that <b>in production these endpoints do not
     * exist</b>: {@code springdoc.api-docs.enabled} and
     * {@code springdoc.swagger-ui.enabled} are {@code false} by default, so
     * they answer 404 and there is no authorization rule to get right. It is
     * the mitigation the threat model asks for T-08: turning them off outside
     * the environments where they are useful, and publishing the contract from
     * the versioned file ({@code docs/api/openapi.yaml}) and not from the
     * runtime.
     *
     * <p>What the UI does need to operate stays closed: the "Try it out"
     * button calls {@code /v1/**}, which requires a token like any other
     * client.
     */
    private static final String[] API_DOCS = {
        "/v3/api-docs", "/v3/api-docs/**", "/v3/api-docs.yaml", "/swagger-ui.html", "/swagger-ui/**"
    };

    private static final long HSTS_SECONDS = 31_536_000L;

    @Bean
    public SecurityFilterChain reservationsSecurityFilterChain(
            HttpSecurity http,
            JwtDecoder jwtDecoder,
            SecurityProperties properties,
            ObjectMapper objectMapper,
            Clock clock,
            SecurityMetrics securityMetrics,
            @Value("${reservations.security.metrics-scrape-open:false}") boolean metricsScrapeOpen)
            throws Exception {
        if (metricsScrapeOpen) {
            log.atWarn()
                    .addKeyValue("event", "startup.wiring")
                    .addKeyValue("component", "security")
                    .addKeyValue("actuator.prometheus", "anonymous")
                    .log("The metrics endpoint is served WITHOUT a token: it is only acceptable "
                            + "while the management port is not exposed to the outside");
        }
        http.csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .cors(cors -> cors.configurationSource(corsConfigurationSource(properties.cors())))
                .headers(headers -> headers
                        // Transport is terminated at the edge; the header is
                        // emitted anyway so that the browser does not try
                        // HTTP again even if someone rewrites a link.
                        .httpStrictTransportSecurity(
                                hsts -> hsts.includeSubDomains(true).maxAgeInSeconds(HSTS_SECONDS))
                        .frameOptions(frame -> frame.deny())
                        .referrerPolicy(
                                referrer -> referrer.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.NO_REFERRER))
                        .contentTypeOptions(Customizer.withDefaults()))
                .authorizeHttpRequests(requests -> requests.requestMatchers(PROBES)
                        .permitAll()
                        .requestMatchers(METRICS_SCRAPE)
                        .access((authentication, context) ->
                                new org.springframework.security.authorization.AuthorizationDecision(metricsScrapeOpen
                                        || (authentication.get() != null
                                                && authentication.get().isAuthenticated())))
                        // The preflight carries no credential by definition.
                        .requestMatchers(HttpMethod.OPTIONS, "/**")
                        .permitAll()
                        .requestMatchers(API_DOCS)
                        .permitAll()
                        // Actuator: in production it lives on the management
                        // port, which is not exposed. Requiring a token on
                        // the application port anyway is belt and braces:
                        // the day someone exposes it by mistake, 'metrics'
                        // (which reveals business volumes) is not left open.
                        // The probes are allowed above.
                        .requestMatchers("/actuator/**")
                        .authenticated()
                        .requestMatchers("/v1/**")
                        .authenticated()
                        // Everything not named above, including whatever is
                        // added tomorrow, is closed.
                        .anyRequest()
                        .denyAll())
                .oauth2ResourceServer(oauth2 -> oauth2.jwt(
                                jwt -> jwt.decoder(jwtDecoder).jwtAuthenticationConverter(new JwtActorConverter()))
                        .authenticationEntryPoint(
                                ProblemDetailAuthenticationHandlers.entryPoint(objectMapper, securityMetrics))
                        .accessDeniedHandler(
                                ProblemDetailAuthenticationHandlers.accessDeniedHandler(objectMapper, securityMetrics)))
                .exceptionHandling(handling -> handling.authenticationEntryPoint(
                                ProblemDetailAuthenticationHandlers.entryPoint(objectMapper, securityMetrics))
                        .accessDeniedHandler(
                                ProblemDetailAuthenticationHandlers.accessDeniedHandler(objectMapper, securityMetrics)))
                // After authentication: this way the quota is counted by
                // identity when there is one, and only falls back to the IP
                // when there is not.
                .addFilterAfter(
                        new RateLimitFilter(properties.rateLimit(), objectMapper, clock, securityMetrics),
                        BasicAuthenticationFilter.class);

        return http.build();
    }

    @Bean
    public JwtDecoder jwtDecoder(SecurityProperties properties) {
        JwtDecoderFactory.requireSecureJwkSetUri(properties.jwt());
        return JwtDecoderFactory.create(properties.jwt());
    }

    /**
     * The correlation id filter, outside the security chain and before it: a
     * 401 also has to be traceable.
     *
     * <p>{@code DispatcherType.ERROR} in addition to {@code REQUEST}: without
     * it, a parsing 400 from the container or a 404 with no handler goes
     * through {@code /error} (another dispatch, with the MDC already cleared)
     * and comes out without an id and without the response header (finding
     * 13). {@code OncePerRequestFilter} does not filter the error dispatch by
     * default, and the registration did not ask for it.
     */
    @Bean
    public FilterRegistrationBean<CorrelationIdFilter> correlationIdFilter() {
        FilterRegistrationBean<CorrelationIdFilter> registration =
                new FilterRegistrationBean<>(new CorrelationIdFilter());
        registration.setOrder(Integer.MIN_VALUE);
        registration.setDispatcherTypes(java.util.EnumSet.of(
                jakarta.servlet.DispatcherType.REQUEST,
                jakarta.servlet.DispatcherType.ASYNC,
                jakarta.servlet.DispatcherType.ERROR));
        return registration;
    }

    /**
     * CORS by explicit allowlist.
     *
     * <p>Never {@code *}: the API is consumed with credentials, and the
     * browser outright rejects the combination of a wildcard with
     * {@code allow-credentials}. More important than the browser's rule is the
     * reason: with a wildcard, any page the user opens can fire requests to the
     * API from their session.
     */
    private static CorsConfigurationSource corsConfigurationSource(SecurityProperties.Cors properties) {
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        if (!properties.enabled()) {
            log.info("CORS off: no 'reservations.security.cors.allowed-origins'");
            return source;
        }
        CorsConfiguration configuration = new CorsConfiguration();
        configuration.setAllowedOrigins(properties.allowedOrigins());
        configuration.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS"));
        configuration.setAllowedHeaders(List.of(
                HttpHeaders.AUTHORIZATION,
                HttpHeaders.CONTENT_TYPE,
                HttpHeaders.IF_MATCH,
                HttpHeaders.IF_NONE_MATCH,
                "Idempotency-Key",
                CorrelationIdFilter.HEADER));
        // Without this the frontend does not see the ETag and cannot send
        // If-Match: the browser exposes only six response headers by default.
        // X-Degraded included: if the frontend does not see it, it cannot
        // warn that the catalog data is outdated, and the header is useless.
        configuration.setExposedHeaders(List.of(
                HttpHeaders.ETAG,
                HttpHeaders.LOCATION,
                HttpHeaders.RETRY_AFTER,
                CorrelationIdFilter.HEADER,
                com.twa.reservations.infrastructure.adapter.in.rest.DegradationHeaderFilter.HEADER));
        configuration.setAllowCredentials(true);
        configuration.setMaxAge(properties.maxAge());

        source.registerCorsConfiguration("/v1/**", configuration);
        log.info("CORS enabled for {}", properties.allowedOrigins());
        return source;
    }
}
