package com.twa.reservations.support;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.twa.reservations.domain.access.Actor;
import com.twa.reservations.domain.access.ActorRole;
import com.twa.reservations.domain.model.Email;
import com.twa.reservations.infrastructure.security.ActorAuthenticationToken;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * Identities for the HTTP edge tests.
 *
 * <p>Two ways, and each one tests something different:
 *
 * <ul>
 *   <li>{@link #as(Actor)} injects the authentication directly. It is what the
 *       slice tests use: what is being tested there is <em>authorization</em>
 *       (what happens when the requester is not the owner) and not token
 *       validation, which has its own tests.</li>
 *   <li>{@link #bearer(Actor)} signs a real JWT with the development key. It
 *       is what the integration test uses, where it does matter that the whole
 *       chain (signature, claims, conversion to {@code Actor}) works end to
 *       end.</li>
 * </ul>
 *
 * <p>The {@code jwt()} of {@code spring-security-test} is not used: it leaves a
 * {@code JwtAuthenticationToken} whose principal is the {@code Jwt}, and this
 * system expects an {@code Actor}. Reproducing it here would test the
 * post-processor instead of the real converter.
 */
public final class SecurityTestSupport {

    /** The same one as in {@code application.yml}: a placeholder, not a secret. */
    public static final String DEV_SECRET = "dev-only-hmac-key-do-not-use-outside-local-0123456789";

    private SecurityTestSupport() {}

    /** Already resolved authentication, for the slice tests. */
    public static RequestPostProcessor as(Actor actor) {
        return authentication(new ActorAuthenticationToken(actor, null));
    }

    public static RequestPostProcessor asOwner() {
        return as(TestFixtures.owner());
    }

    public static RequestPostProcessor asStranger() {
        return as(TestFixtures.stranger());
    }

    public static RequestPostProcessor asBackoffice() {
        return as(TestFixtures.backoffice());
    }

    /** Really signed HMAC token, for the integration tests. */
    public static String bearer(Actor actor) {
        return "Bearer " + token(actor, Instant.now().plusSeconds(300));
    }

    /** Already expired token: used to test that expiration is checked. */
    public static String expiredBearer(Actor actor) {
        return "Bearer " + token(actor, Instant.now().minusSeconds(60));
    }

    public static String token(Actor actor, Instant expiresAt) {
        try {
            JWTClaimsSet claims = new JWTClaimsSet.Builder()
                    .subject(actor.email().value())
                    .claim("email", actor.email().value())
                    .claim("given_name", actor.firstName())
                    .claim("family_name", actor.lastName())
                    .claim("roles", actor.roles().stream().map(ActorRole::name).toList())
                    .issueTime(Date.from(Instant.now().minusSeconds(5)))
                    .expirationTime(Date.from(expiresAt))
                    .build();

            SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
            jwt.sign(new MACSigner(DEV_SECRET.getBytes(StandardCharsets.UTF_8)));
            return jwt.serialize();
        } catch (Exception e) {
            throw new IllegalStateException("Could not sign the test token", e);
        }
    }

    /** Token signed with ANOTHER key: it has to be rejected. */
    public static String forgedBearer(Actor actor) {
        try {
            JWTClaimsSet claims = new JWTClaimsSet.Builder()
                    .subject(actor.email().value())
                    .claim("email", actor.email().value())
                    .claim("given_name", actor.firstName())
                    .claim("family_name", actor.lastName())
                    .claim("roles", List.of(ActorRole.BACKOFFICE.name()))
                    .expirationTime(Date.from(Instant.now().plusSeconds(300)))
                    .build();

            SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
            jwt.sign(new MACSigner("some-other-key-of-32-bytes-or-more-0123456".getBytes(StandardCharsets.UTF_8)));
            return "Bearer " + jwt.serialize();
        } catch (Exception e) {
            throw new IllegalStateException("Could not sign the forged token", e);
        }
    }

    /** Convenience actor with an arbitrary email. */
    public static Actor customer(String email) {
        return Actor.customer(Email.of(email), "FirstName", "LastName");
    }
}
