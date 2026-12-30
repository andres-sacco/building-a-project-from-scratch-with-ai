package com.twa.reservations.infrastructure.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.twa.reservations.domain.access.Actor;
import com.twa.reservations.domain.access.ActorRole;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;

/**
 * The boundary between the token and the domain.
 *
 * <p>It is the only place where it is decided which claim means what, so it is
 * the only place where it has to be tested. What matters most here is not the
 * happy path: it is that an incomplete token, or one with an unknown role,
 * does <b>not</b> produce a half-built actor or a privilege nobody granted.
 */
@DisplayName("Conversion of the token to the domain actor")
class JwtActorConverterTest {

    private final JwtActorConverter converter = new JwtActorConverter();

    private static Jwt jwt(Map<String, Object> claims) {
        Jwt.Builder builder = Jwt.withTokenValue("token")
                .header("alg", "HS256")
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(300));
        claims.forEach(builder::claim);
        return builder.build();
    }

    private Actor actorOf(Map<String, Object> claims) {
        return (Actor) converter.convert(jwt(claims)).getPrincipal();
    }

    @Test
    @DisplayName("builds the actor with the email, first name and last name from the token")
    void buildsTheActor() {
        Actor actor = actorOf(Map.of(
                "email", "ana.perez@example.com",
                "given_name", "Ana",
                "family_name", "Pérez"));

        assertThat(actor.email().value()).isEqualTo("ana.perez@example.com");
        assertThat(actor.firstName()).isEqualTo("Ana");
        assertThat(actor.lastName()).isEqualTo("Pérez");
    }

    @Test
    @DisplayName("without a roles claim, the actor is a customer: privilege is never inferred")
    void defaultsToTheSmallestRole() {
        Actor actor = actorOf(Map.of("email", "ana.perez@example.com", "given_name", "Ana", "family_name", "Pérez"));

        assertThat(actor.roles()).containsExactly(ActorRole.CUSTOMER);
        assertThat(actor.actsOnBehalfOfOthers()).isFalse();
    }

    @Test
    @DisplayName("recognizes backoffice and partner, in the roles list or in the OAuth2 scope")
    void recognisesPrivilegedRoles() {
        assertThat(actorOf(Map.of(
                                "email",
                                "s@example.com",
                                "given_name",
                                "S",
                                "family_name",
                                "R",
                                "roles",
                                List.of("backoffice")))
                        .actsOnBehalfOfOthers())
                .isTrue();
        assertThat(actorOf(Map.of(
                                "email",
                                "s@example.com",
                                "given_name",
                                "S",
                                "family_name",
                                "R",
                                "roles",
                                List.of("PARTNER")))
                        .actsOnBehalfOfOthers())
                .isTrue();
        assertThat(actorOf(Map.of(
                                "email",
                                "s@example.com",
                                "given_name",
                                "S",
                                "family_name",
                                "R",
                                "scope",
                                "openid backoffice"))
                        .actsOnBehalfOfOthers())
                .isTrue();
    }

    @Test
    @DisplayName("a role we do not know grants nothing")
    void ignoresUnknownRoles() {
        Actor actor = actorOf(Map.of(
                "email",
                "s@example.com",
                "given_name",
                "S",
                "family_name",
                "R",
                "roles",
                List.of("superadmin", "root", "admin")));

        assertThat(actor.roles()).containsExactly(ActorRole.CUSTOMER);
    }

    @Test
    @DisplayName("uses the 'sub' as the identity only if it is an email")
    void fallsBackToSubject() {
        Actor actor = actorOf(Map.of("sub", "ana.perez@example.com", "given_name", "Ana", "family_name", "Pérez"));

        assertThat(actor.email().value()).isEqualTo("ana.perez@example.com");
    }

    @Test
    @DisplayName("an opaque 'sub' without an email claim is an invalid token, not an anonymous actor")
    void rejectsAnOpaqueSubjectWithoutEmail() {
        assertThatThrownBy(() -> actorOf(Map.of(
                        "sub", "a1b2c3d4-0000-0000-0000-000000000000", "given_name", "Ana", "family_name", "Pérez")))
                .isInstanceOf(InvalidBearerTokenException.class);
    }

    @Test
    @DisplayName("without a first name or last name the token is rejected instead of making up the data")
    void rejectsIncompleteTokens() {
        assertThatThrownBy(() -> actorOf(Map.of("email", "a@example.com", "family_name", "Pérez")))
                .isInstanceOf(InvalidBearerTokenException.class)
                .hasMessageContaining("given_name");
        assertThatThrownBy(() -> actorOf(Map.of("email", "a@example.com", "given_name", "Ana")))
                .isInstanceOf(InvalidBearerTokenException.class)
                .hasMessageContaining("family_name");
    }

    @Test
    @DisplayName("the error names the claim and never its value")
    void doesNotEchoTheClaimValue() {
        // The cause is left out on purpose: OAuth2AuthenticationException
        // adopts the cause's message as its own, and the domain one names the
        // email that failed validation. An error detail ends up in consoles,
        // in screenshots and in support tickets.
        assertThatThrownBy(() -> actorOf(Map.of("email", "not-an-email", "given_name", "Ana", "family_name", "Pérez")))
                .isInstanceOf(InvalidBearerTokenException.class)
                .hasMessageContaining("email")
                .hasMessageNotContaining("not-an-email")
                .hasNoCause();
    }

    @Test
    @DisplayName("the authorities come from the roles, so the edge can keep using them")
    void exposesAuthorities() {
        var authentication = converter.convert(jwt(Map.of(
                "email", "s@example.com", "given_name", "S", "family_name", "R", "roles", List.of("backoffice"))));

        assertThat(authentication.getAuthorities()).extracting(Object::toString).containsExactly("ROLE_BACKOFFICE");
        assertThat(authentication.getName()).isEqualTo("s@example.com");
    }
}
