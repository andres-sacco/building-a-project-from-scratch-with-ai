package com.twa.reservations.infrastructure.security;

import com.twa.reservations.domain.access.Actor;
import com.twa.reservations.domain.access.ActorRole;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * The Spring Security authentication with a domain {@link Actor} inside.
 *
 * <p>It is the only piece that joins the two worlds, and it is on this side on
 * purpose: the {@code principal} that the adapters and the use cases see is the
 * {@code Actor}, not a {@code Jwt}. If the principal were the token, every
 * layer that wanted to know who is asking for something would have to read
 * claims, and the decision of which claim means what would be spread across
 * the whole code instead of being in {@link JwtActorConverter}.
 *
 * <p>The authorities are derived from the roles so that Spring's mechanisms
 * ({@code hasRole}, {@code @PreAuthorize}) keep working at the edge. The
 * authorization that matters, the resource one, does not use them: the domain
 * decides it with the {@code Actor}.
 */
public final class ActorAuthenticationToken extends AbstractAuthenticationToken {

    private static final String ROLE_PREFIX = "ROLE_";

    private final Actor actor;
    private final transient Jwt token;

    public ActorAuthenticationToken(Actor actor, Jwt token) {
        super(authoritiesOf(actor));
        this.actor = Objects.requireNonNull(actor, "The actor is required");
        this.token = token;
        setAuthenticated(true);
    }

    private static Set<GrantedAuthority> authoritiesOf(Actor actor) {
        Objects.requireNonNull(actor, "The actor is required");
        return actor.roles().stream()
                .map(ActorRole::name)
                .map(role -> (GrantedAuthority) new SimpleGrantedAuthority(ROLE_PREFIX + role))
                .collect(Collectors.toUnmodifiableSet());
    }

    /** The principal is the domain model: it is what the use cases receive. */
    @Override
    public Actor getPrincipal() {
        return actor;
    }

    /** The validated token. It is not exposed inward: only the edge uses it. */
    @Override
    public Jwt getCredentials() {
        return token;
    }

    @Override
    public String getName() {
        return actor.email().value();
    }
}
