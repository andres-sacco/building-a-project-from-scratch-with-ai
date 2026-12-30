package com.twa.reservations.domain.access;

import com.twa.reservations.domain.model.Email;
import com.twa.reservations.domain.model.Reservation;
import java.util.Objects;
import java.util.Optional;

/**
 * Who can see and touch which reservation.
 *
 * <p>It is a business rule, not a framework setting: "a reservation belongs to
 * a single user" is the same sentence found on the first line of the API
 * description. That is why it lives in the domain and not in a
 * {@code SecurityFilterChain} or a {@code @PreAuthorize}: an annotation on the
 * controller only protects that controller, and the day a messaging consumer
 * or a gRPC client comes in, the rule has to be written again.
 *
 * <p>The class does not know what a 403 or a 404 is. It returns decisions; the
 * use case translates them into exceptions and the inbound adapter, into
 * status codes.
 *
 * <h2>Why the owner cannot tell someone else's reservation from a nonexistent one</h2>
 * {@link #canRead(Actor, Reservation)} returns {@code false} in both cases and
 * the use case answers the same thing: the reservation does not exist for
 * you. If the answer were 403 for someone else's reservation and 404 for a
 * nonexistent one, the pair of codes would be an oracle: walking through the
 * ids would tell exactly how many reservations exist in the system and which
 * ones are taken, which is half of the enumeration that had to be closed.
 */
public final class ReservationAccessPolicy {

    private ReservationAccessPolicy() {}

    /**
     * Whether the actor can see the reservation: it is theirs, or they have
     * the role that reaches other users' reservations.
     */
    public static boolean canRead(Actor actor, Reservation reservation) {
        Objects.requireNonNull(actor, "The requester is required");
        Objects.requireNonNull(reservation, "The reservation is required");
        return actor.actsOnBehalfOfOthers() || isOwner(actor, reservation);
    }

    /**
     * Whether the actor can modify or cancel the reservation.
     *
     * <p>Today it matches reading, and it is kept separate on purpose: writing
     * to someone else's reservation and looking at it are two different
     * permissions, and the day a read-only role (analytics, first-level
     * support) enters the system, the change goes here and not spread across
     * five use cases.
     */
    public static boolean canWrite(Actor actor, Reservation reservation) {
        return canRead(actor, reservation);
    }

    /** Whether the reservation belongs to the actor, with no privileges involved. */
    public static boolean isOwner(Actor actor, Reservation reservation) {
        Objects.requireNonNull(actor, "The requester is required");
        Objects.requireNonNull(reservation, "The reservation is required");
        return reservation.user().email().equals(actor.email());
    }

    /**
     * Resolves which user a list is filtered by.
     *
     * <p>The filter stops being a query parameter the client can do whatever
     * it wants with and becomes a domain decision:
     *
     * <ul>
     *   <li>Owner without a filter → their own is imposed. They can never ask for "all".</li>
     *   <li>Owner with their own email → it is respected; redundant but valid.</li>
     *   <li>Owner with someone else's email → {@link ReservationAccessDeniedException}.
     *       Here an explicit rejection is the right answer rather than an empty
     *       list: the client knows its own email, so the rejection reveals
     *       nothing it did not already know, and a silent empty list hides a
     *       client bug.</li>
     *   <li>Backoffice → whatever it asks for is respected, including "no filter".</li>
     * </ul>
     *
     * @param requestedOwner the filter the client asked for, if any
     * @return the effective filter; empty only if the actor can list everything
     */
    public static Optional<Email> ownerFilterFor(Actor actor, Optional<Email> requestedOwner) {
        Objects.requireNonNull(actor, "The requester is required");
        Objects.requireNonNull(requestedOwner, "The filter is required (use Optional.empty() when not filtering)");

        if (actor.actsOnBehalfOfOthers()) {
            return requestedOwner;
        }
        if (requestedOwner.isPresent() && !requestedOwner.get().equals(actor.email())) {
            // Without naming the requester. An exception message ends up in a
            // log and in an error body, and both are systems with a different
            // retention and perimeter than the database. Who asked for what is
            // recorded in the `audit_log` row, which exists for that purpose.
            throw new ReservationAccessDeniedException("The requester cannot list another user's reservations");
        }
        return Optional.of(actor.email());
    }
}
