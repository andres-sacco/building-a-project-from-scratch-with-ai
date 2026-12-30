package com.twa.reservations.infrastructure.security;

import com.twa.reservations.domain.access.Actor;
import com.twa.reservations.domain.access.ActorRole;
import com.twa.reservations.domain.exception.InvalidUserException;
import com.twa.reservations.domain.model.Email;
import com.twa.reservations.infrastructure.logging.ActorRef;
import com.twa.reservations.infrastructure.logging.LogFields;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;

/**
 * Translates the validated token into the domain {@link Actor}.
 *
 * <p>It is the boundary: in here we talk about claims, and from here inward we
 * talk about an actor with an email and some roles. Everything that depends on
 * the issuer (what the email claim is called, whether the roles come in
 * {@code roles} or in {@code scope}) lives only in this class, and changing
 * the identity provider means changing it.
 *
 * <h2>An incomplete token is an invalid token</h2>
 * If the email, the first name or the last name is missing, no partial actor
 * is built nor filled in with made-up values: it is rejected with 401. A
 * half-built actor would end up registering a user with fabricated data (which
 * is exactly what was meant to be taken out of the request body) and, worse,
 * it would make the identity used for authorization depend on a default of
 * ours and not on what the issuer stated.
 *
 * <h2>Why the default role is the smallest one</h2>
 * A token without a roles claim is an owner. Never backoffice: the privilege
 * is granted explicitly or it does not exist.
 *
 * <h2>The rejection messages are in ASCII</h2>
 * It is not carelessness. The description of an
 * {@code InvalidBearerTokenException} ends up in the {@code error_description}
 * of the {@code WWW-Authenticate} header, and RFC 6750 restricts that field to
 * printable ASCII without quotes or backslashes. Spring checks it: a
 * description with an accented character is discarded entirely and replaced by
 * "Invalid token", so the server log loses the only useful data. The full
 * detail, with any non-ASCII characters, goes to the log separately.
 */
public class JwtActorConverter implements Converter<Jwt, AbstractAuthenticationToken> {

    private static final Logger log = LoggerFactory.getLogger(JwtActorConverter.class);

    /** Identity. {@code email} is preferred and it falls back to {@code sub} only if it is an email. */
    static final String EMAIL_CLAIM = "email";

    static final String SUBJECT_CLAIM = "sub";

    static final String GIVEN_NAME_CLAIM = "given_name";

    static final String FAMILY_NAME_CLAIM = "family_name";

    /** Business roles. Both the IdP's own list and the OAuth2 {@code scope} are accepted. */
    static final String ROLES_CLAIM = "roles";

    static final String SCOPE_CLAIM = "scope";

    @Override
    public AbstractAuthenticationToken convert(Jwt jwt) {
        Email email = emailOf(jwt);
        String firstName = requiredClaim(jwt, GIVEN_NAME_CLAIM);
        String lastName = requiredClaim(jwt, FAMILY_NAME_CLAIM);

        try {
            ActorAuthenticationToken token =
                    new ActorAuthenticationToken(new Actor(email, firstName, lastName, rolesOf(jwt)), jwt);
            // The requester's pseudonym goes into the MDC HERE and not in the
            // access log, and the reason is filter order: the access log runs
            // OUTSIDE the security chain, so by the time it gets control back
            // the SecurityContext is already cleared. What survives is the
            // MDC, which is cleared by CorrelationIdFilter, which is even
            // further out.
            //
            // It is the pseudonym and never the email: the log leaves the
            // perimeter toward an indexed system with a different retention.
            MDC.put(LogFields.ACTOR_REF, ActorRef.of(email.value()));
            return token;
        } catch (InvalidUserException e) {
            // Without the cause: OAuth2AuthenticationException adopts the
            // cause's message as its own, and that message names the value of
            // the claim. The detail that goes out to the client is not the
            // place to reflect it.
            log.debug("Token rejected: the requester is not valid", e);
            throw new InvalidBearerTokenException("The token is not enough to identify the requester");
        }
    }

    private static Email emailOf(Jwt jwt) {
        String claimed = stringClaim(jwt, EMAIL_CLAIM);
        if (claimed == null) {
            claimed = stringClaim(jwt, SUBJECT_CLAIM);
        }
        if (claimed == null) {
            throw new InvalidBearerTokenException(
                    "The token has neither the '%s' claim nor a usable '%s'".formatted(EMAIL_CLAIM, SUBJECT_CLAIM));
        }
        try {
            return Email.of(claimed);
        } catch (InvalidUserException e) {
            // The response names the claim, not its value: the detail of an
            // error is not the place to reflect an identity. The cause is not
            // attached on purpose: OAuth2AuthenticationException adopts the
            // cause's message, and that message does carry the value.
            log.debug("Token rejected: the identity claim is not an email", e);
            throw new InvalidBearerTokenException(
                    "The token's '%s' claim is not formatted as an email".formatted(EMAIL_CLAIM));
        }
    }

    private static String requiredClaim(Jwt jwt, String claim) {
        String value = stringClaim(jwt, claim);
        if (value == null) {
            throw new InvalidBearerTokenException("The token is missing the required claim '%s'".formatted(claim));
        }
        return value;
    }

    private static String stringClaim(Jwt jwt, String claim) {
        Object value = jwt.getClaim(claim);
        if (value instanceof String text && !text.isBlank()) {
            return text.trim();
        }
        return null;
    }

    /**
     * Roles of the token. Two forms are read because issuers differ, and
     * neither grants anything that is not written: an unknown value is ignored
     * silently instead of being mapped to something "similar".
     */
    private static Set<ActorRole> rolesOf(Jwt jwt) {
        Set<ActorRole> roles = new LinkedHashSet<>();
        for (String claimed : rawRoles(jwt)) {
            switch (claimed.toUpperCase(Locale.ROOT)) {
                case "BACKOFFICE", "PARTNER" -> roles.add(ActorRole.BACKOFFICE);
                case "CUSTOMER" -> roles.add(ActorRole.CUSTOMER);
                default -> {
                    /* a role we do not know: it grants nothing */
                }
            }
        }
        if (roles.isEmpty()) {
            roles.add(ActorRole.CUSTOMER);
        }
        return roles;
    }

    private static Collection<String> rawRoles(Jwt jwt) {
        Object claim = jwt.getClaim(ROLES_CLAIM);
        if (claim instanceof Collection<?> values) {
            return values.stream()
                    .filter(String.class::isInstance)
                    .map(String.class::cast)
                    .toList();
        }
        // 'scope' is a space-separated string: that is what RFC 6749 says.
        String scope = stringClaim(jwt, SCOPE_CLAIM);
        return scope == null ? List.of() : List.of(scope.split("\\s+"));
    }
}
