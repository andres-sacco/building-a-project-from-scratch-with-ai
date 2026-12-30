package com.twa.reservations.domain.access;

import com.twa.reservations.domain.exception.InvalidUserException;
import com.twa.reservations.domain.model.Email;
import java.util.Objects;
import java.util.Set;

/**
 * Who makes the request, in business terms.
 *
 * <p>It is the missing piece: until now the use cases received <em>what</em>
 * had to be done but not <em>who</em> asked for it, and without that,
 * per-resource authorization cannot be expressed anywhere except in the
 * controller, where it stays tied to the next inbound adapter that remembers
 * to check it.
 *
 * <p>The {@code Actor} belongs to the domain on purpose: it knows nothing about
 * JWT, {@code Authentication}, or any Spring Security class. The inbound
 * adapter builds it from whatever credentials are available (today a Bearer
 * token, tomorrow a client certificate or a partner signature) and the domain
 * decides with it. That is what lets {@link ReservationAccessPolicy} be
 * tested without starting a context.
 *
 * <p>The email is the identity: it is the same identifier the API has used to
 * identify the user since day one. First and last name come from the token
 * issuer because the user is registered as a side effect of making a
 * reservation, and it can no longer take them from the request body: letting
 * the client declare on whose behalf it was booking was exactly the
 * impersonation that had to be closed.
 *
 * @param email     identity of the requester, as asserted by the token issuer
 * @param firstName first name, to register the user on their first reservation
 * @param lastName  last name, for the same purpose
 * @param roles     business roles; never empty
 */
public record Actor(Email email, String firstName, String lastName, Set<ActorRole> roles) {

    public Actor {
        Objects.requireNonNull(email, "The requester identity is required");
        Objects.requireNonNull(roles, "The roles are required");
        if (roles.isEmpty()) {
            throw new InvalidUserException("The requester %s has no role".formatted(email));
        }
        firstName = requireText(firstName, "first name");
        lastName = requireText(lastName, "last name");
        roles = Set.copyOf(roles);
    }

    /** Owner without privileges: the normal case. */
    public static Actor customer(Email email, String firstName, String lastName) {
        return new Actor(email, firstName, lastName, Set.of(ActorRole.CUSTOMER));
    }

    /** Internal operations: reaches other users' reservations, with auditing. */
    public static Actor backoffice(Email email, String firstName, String lastName) {
        return new Actor(email, firstName, lastName, Set.of(ActorRole.BACKOFFICE));
    }

    public boolean hasRole(ActorRole role) {
        return roles.contains(role);
    }

    /** Whether it can operate on reservations that are not its own. */
    public boolean actsOnBehalfOfOthers() {
        return hasRole(ActorRole.BACKOFFICE);
    }

    /**
     * Without the email.
     *
     * <p>It used to say "safe representation for logs" and wrote the whole
     * email. The premise ("masking belongs to the adapter that logs") holds
     * for the fields the adapter CHOOSES to write, and does not hold for a
     * {@code toString()}: a {@code toString()} ends up in a log without
     * anyone deciding it. The sensitive-data gate found it where it was
     * predictable that it would show up: Spring Security writes the whole
     * principal in a {@code DEBUG} line of its own filter, and our adapter
     * has no say there.
     *
     * <p>What remains identifies the actor without identifying the person:
     * the same stable pseudonym that the access log carries. Whoever needs
     * the email has {@link #email()}, which is an explicit decision of
     * whoever writes the line.
     *
     * <p>The pseudonym is computed here, in the domain, and not with
     * {@code infrastructure.logging.ActorRef}: the domain cannot depend on
     * infrastructure, and ArchUnit checks it. Both use the same 12 hex chars
     * of {@code sha256}, and {@code ActorTest} ensures that they match.
     */
    @Override
    public String toString() {
        return "Actor[ref=%s, roles=%s]".formatted(reference(), roles);
    }

    /**
     * Stable pseudonym of the actor: the first 12 hex chars of
     * {@code sha256(email)}.
     *
     * <p>It is not anonymization (with the list of emails, the hash can be
     * reversed by trial) but pseudonymization, and it is enough for what it
     * does: the log stops being a list of emails indexed in a system with a
     * different retention, while keeping the ability to say "these N lines
     * come from the same requester".
     */
    public String reference() {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(email.value()
                    .trim()
                    .toLowerCase(java.util.Locale.ROOT)
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(hash).substring(0, REFERENCE_LENGTH);
        } catch (java.security.NoSuchAlgorithmException e) {
            // SHA-256 is mandatory in every JVM. If it were missing, the right
            // thing is to write nothing rather than the raw value.
            return "anon";
        }
    }

    /** 48 bits: a collision is negligible and its cost is a panel, not a decision. */
    private static final int REFERENCE_LENGTH = 12;

    private static String requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new InvalidUserException(
                    "The requester %s is required: the token does not include it".formatted(field));
        }
        return value.trim();
    }
}
