package com.twa.reservations.infrastructure.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The startup invariant: <b>no combination of properties can produce an
 * application that starts without validating tokens</b>.
 *
 * <p>It is what tells a protection apart from a protection someone turned off
 * by accident with an empty environment variable.
 */
@DisplayName("Token validator configuration")
class JwtDecoderFactoryTest {

    private static final String DEV_SECRET = "dev-only-hmac-key-do-not-use-outside-local-0123456789";

    private static SecurityProperties.Jwt jwt(String jwkSetUri, Boolean devTokens, String devSecret) {
        return new SecurityProperties.Jwt(jwkSetUri, null, null, devTokens, devSecret);
    }

    @Test
    @DisplayName("with JWKS configured, it validates against the issuer")
    void buildsARemoteDecoder() {
        // It does not connect when built: the keys are fetched on the first
        // validation, so this does not depend on the network.
        assertThat(JwtDecoderFactory.create(jwt("https://idp.example/.well-known/jwks.json", false, null)))
                .isNotNull();
    }

    @Test
    @DisplayName("without JWKS and with development tokens turned off, the application does not start")
    void refusesToStartWithoutAWayToValidate() {
        assertThatThrownBy(() -> JwtDecoderFactory.create(jwt(null, false, DEV_SECRET)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("jwk-set-uri");
    }

    @Test
    @DisplayName("with development tokens on and no key, it does not start either")
    void refusesToStartWithoutADevSecret() {
        assertThatThrownBy(() -> JwtDecoderFactory.create(jwt(null, true, null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("dev-secret");
    }

    @Test
    @DisplayName("rejects a development key that is too short for HMAC-SHA256")
    void refusesAWeakDevSecret() {
        assertThatThrownBy(() -> JwtDecoderFactory.create(jwt(null, true, "short")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("32 bytes");
    }

    @Test
    @DisplayName("a JWKS over http:// is not accepted: anyone in the path could serve other keys")
    void requiresHttpsForTheJwks() {
        assertThatThrownBy(() ->
                        JwtDecoderFactory.requireSecureJwkSetUri(jwt("http://idp.example/jwks.json", false, null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("HTTPS");
    }

    @Test
    @DisplayName("localhost is exempt, so a local IdP can be run")
    void allowsALocalIssuer() {
        JwtDecoderFactory.requireSecureJwkSetUri(jwt("http://localhost:9000/jwks.json", false, null));
    }

    @Test
    @DisplayName("the published development key is recognized: it is what allows a warning at startup")
    void detectsThePublishedDevelopmentSecret() {
        assertThat(jwt(null, true, DEV_SECRET).usesPublishedDevSecret()).isTrue();
        assertThat(jwt(null, true, "a-key-of-our-own-longer-than-32-bytes-0123").usesPublishedDevSecret())
                .isFalse();
    }
}
