package com.twa.reservations.infrastructure.security;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

/**
 * Builds the Bearer token decoder according to how the environment is
 * configured, and refuses to start if the configuration does not add up.
 *
 * <p>There is a single rule: <b>no combination of properties can produce an
 * application that starts without validating tokens</b>. There is no "no
 * security" mode nor a silent fallback; if configuration is missing, the
 * context does not start. It is the difference between a protection and a
 * protection someone turned off by accident with an empty environment
 * variable.
 *
 * <h2>Validations</h2>
 * Signature, expiration and {@code nbf} always. Issuer and audience, if they
 * are configured (and in any real environment they are). The audience is what
 * keeps a token that the same IdP issued for another service from working
 * here: without it, any application of the same issuer becomes a way in.
 */
public final class JwtDecoderFactory {

    private static final Logger log = LoggerFactory.getLogger(JwtDecoderFactory.class);

    /** HMAC-SHA256 requires at least 256 bits of key; below that Nimbus fails when signing. */
    private static final int MIN_SECRET_BYTES = 32;

    private static final String HMAC_ALGORITHM = "HmacSHA256";

    private JwtDecoderFactory() {}

    public static JwtDecoder create(SecurityProperties.Jwt properties) {
        Objects.requireNonNull(properties, "The token configuration is required");

        if (properties.hasJwkSetUri()) {
            log.info("Bearer tokens: validated against the JWKS at {}", properties.jwkSetUri());
            return withValidators(
                    NimbusJwtDecoder.withJwkSetUri(properties.jwkSetUri()).build(), properties);
        }
        if (!properties.devTokensEnabled()) {
            throw new IllegalStateException("""
                    Security misconfigured: there is no 'reservations.security.jwt.jwk-set-uri' and development \
                    tokens are off. The application does not start without a way to validate tokens.""");
        }
        return devDecoder(properties);
    }

    /**
     * Development HMAC decoder.
     *
     * <p>The warning is big on purpose and shows up on every startup: a
     * symmetric key published in the repository means that anyone who reads
     * the code can issue themselves a token, and that has to be impossible to
     * mistake for a configured environment.
     */
    private static JwtDecoder devDecoder(SecurityProperties.Jwt properties) {
        if (!properties.hasDevSecret()) {
            throw new IllegalStateException("""
                    Security misconfigured: development tokens are on but there is no \
                    'reservations.security.jwt.dev-secret'.""");
        }
        byte[] key = properties.devSecret().getBytes(StandardCharsets.UTF_8);
        if (key.length < MIN_SECRET_BYTES) {
            throw new IllegalStateException(
                    "The development key needs at least %d bytes and has %d".formatted(MIN_SECRET_BYTES, key.length));
        }
        // See the equivalent comment in PiiCipher: one event, one record.
        log.atWarn()
                .addKeyValue("event", "startup.wiring")
                .addKeyValue("component", "jwt-decoder")
                .addKeyValue("jwt.tokens.source", "dev")
                .addKeyValue("remediation", "reservations.security.jwt.jwk-set-uri + dev-tokens=false")
                .log("Tokens signed with a known symmetric key are accepted");
        return withValidators(
                NimbusJwtDecoder.withSecretKey(new SecretKeySpec(key, HMAC_ALGORITHM))
                        .build(),
                properties);
    }

    private static NimbusJwtDecoder withValidators(NimbusJwtDecoder decoder, SecurityProperties.Jwt properties) {
        Collection<OAuth2TokenValidator<Jwt>> validators = new ArrayList<>(List.of(new JwtTimestampValidator()));

        if (properties.hasIssuer()) {
            validators.add(JwtValidators.createDefaultWithIssuer(properties.issuer()));
        }
        if (properties.hasAudience()) {
            validators.add(new JwtClaimValidator<List<String>>(
                    JwtClaimNames.AUD, audiences -> audiences != null && audiences.contains(properties.audience())));
        }
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(validators));
        return decoder;
    }

    /**
     * Checks that the configured issuer is reachable over HTTPS. A JWKS over
     * {@code http://} leaves signature validation at the mercy of anyone on
     * the path: serving another set of keys would be enough.
     */
    public static void requireSecureJwkSetUri(SecurityProperties.Jwt properties) {
        if (properties.hasJwkSetUri()
                && !properties.jwkSetUri().startsWith("https://")
                && !properties.jwkSetUri().startsWith("http://localhost")) {
            throw new IllegalStateException(
                    "The JWKS has to be served over HTTPS: '%s' is not".formatted(properties.jwkSetUri()));
        }
    }
}
