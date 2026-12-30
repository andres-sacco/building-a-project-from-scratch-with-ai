package com.twa.reservations.infrastructure.security;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration of the security layer.
 *
 * <p>No sensitive value has a default in the code or in the YAML: the
 * development signing key is a placeholder published on purpose
 * ({@link Jwt#DEV_SECRET_MARKER}) and the application <b>rejects</b> it as soon
 * as development tokens are turned off. Everything else (issuer, audience,
 * allowed origins, quotas) is per-environment configuration, not a secret.
 *
 * @param jwt       validation of the Bearer token
 * @param cors      origins allowed for the frontends
 * @param rateLimit quotas per identity and per IP
 */
@ConfigurationProperties(prefix = "reservations.security")
public record SecurityProperties(Jwt jwt, Cors cors, RateLimit rateLimit) {

    public SecurityProperties {
        if (jwt == null) {
            jwt = new Jwt(null, null, null, null, null);
        }
        if (cors == null) {
            cors = new Cors(null, null);
        }
        if (rateLimit == null) {
            rateLimit = new RateLimit(null, null, null, null);
        }
    }

    /**
     * Validation of the token.
     *
     * <p>Two modes, and the first one configured wins:
     * <ol>
     *   <li><b>{@code jwk-set-uri}</b>: the mode of any real environment. The
     *       keys are published by the issuer, they rotate without us touching
     *       anything and this service never sees a private key.</li>
     *   <li><b>{@code dev-secret}</b>: symmetric HMAC, to start the
     *       application and run the tests without an IdP. That this mode
     *       exists is what keeps the build from depending on an external
     *       service; that it is turned off by configuration in any other
     *       environment is what keeps it from being a hole.</li>
     * </ol>
     *
     * @param jwkSetUri     JWKS of the issuer; empty locally
     * @param issuer        expected issuer in the {@code iss} claim
     * @param audience      expected audience in {@code aud}: so that a token
     *                      issued for another service of the same IdP does not
     *                      work here
     * @param devTokens     whether tokens signed with {@code devSecret} are accepted
     * @param devSecret     development HMAC key; never a real secret
     */
    public record Jwt(String jwkSetUri, String issuer, String audience, Boolean devTokens, String devSecret) {

        /**
         * Marker of the development placeholder. The application refuses to
         * start with this value if development tokens are off, so it cannot
         * reach production by oversight.
         */
        public static final String DEV_SECRET_MARKER = "dev-only";

        public Jwt {
            if (devTokens == null) {
                devTokens = Boolean.TRUE;
            }
        }

        public boolean hasJwkSetUri() {
            return jwkSetUri != null && !jwkSetUri.isBlank();
        }

        public boolean devTokensEnabled() {
            return Boolean.TRUE.equals(devTokens);
        }

        public boolean hasDevSecret() {
            return devSecret != null && !devSecret.isBlank();
        }

        public boolean usesPublishedDevSecret() {
            return hasDevSecret() && devSecret.contains(DEV_SECRET_MARKER);
        }

        public boolean hasIssuer() {
            return issuer != null && !issuer.isBlank();
        }

        public boolean hasAudience() {
            return audience != null && !audience.isBlank();
        }
    }

    /**
     * CORS.
     *
     * <p>The list is explicit per environment and never {@code *}: the API is
     * consumed from several frontends, and the pressure of "just make the
     * mobile one work" is exactly what ends in a stray
     * {@code @CrossOrigin("*")} in a controller. Here the decision is in
     * configuration, in a single place and reviewable in a diff.
     *
     * @param allowedOrigins allowed origins; empty leaves CORS off
     * @param maxAge         how long the browser can cache the preflight
     */
    public record Cors(List<String> allowedOrigins, Duration maxAge) {

        public Cors {
            allowedOrigins = allowedOrigins == null ? List.of() : List.copyOf(allowedOrigins);
            if (maxAge == null) {
                maxAge = Duration.ofMinutes(30);
            }
        }

        public boolean enabled() {
            return !allowedOrigins.isEmpty();
        }
    }

    /**
     * Edge quotas.
     *
     * <p>The right place for this is the gateway, not the process: a filter
     * in the application has already spent the thread, the connection and the
     * parsing of the request it is about to reject, and each instance keeps
     * its own count. It exists anyway because it is the last line: if the
     * gateway goes down, gets misconfigured or someone reaches the port from
     * inside the network, this is still there. The quotas are sized so that
     * they do not hit a legitimate client but do hit a scraper.
     *
     * @param enabled      allows turning it off when the gateway already does it
     * @param window       window of the quota
     * @param reads        reads per window and per identity
     * @param writes       writes per window and per identity, more expensive
     */
    public record RateLimit(Boolean enabled, Duration window, Integer reads, Integer writes) {

        public RateLimit {
            if (enabled == null) {
                enabled = Boolean.TRUE;
            }
            if (window == null) {
                window = Duration.ofMinutes(1);
            }
            if (reads == null || reads < 1) {
                reads = 120;
            }
            if (writes == null || writes < 1) {
                writes = 20;
            }
        }

        public boolean isEnabled() {
            return Boolean.TRUE.equals(enabled);
        }
    }
}
