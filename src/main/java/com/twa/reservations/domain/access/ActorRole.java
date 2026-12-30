package com.twa.reservations.domain.access;

/**
 * Business role of whoever makes the request.
 *
 * <p>It is not a Spring Security authority or an OAuth scope: it is the
 * business distinction between <em>the owner of a reservation</em> and
 * <em>whoever operates on other users' reservations</em>. The security adapter
 * translates whatever comes in the token ({@code roles} claim, {@code scope},
 * IdP groups) into these two values, and the domain decides with them without
 * knowing where they came from.
 *
 * <p>It is deliberately kept small. Each new role is a new authorization rule
 * that has to be written in {@link ReservationAccessPolicy} and tested; an
 * enumeration that grows while the rules do not is an enumeration that is not
 * being used.
 */
public enum ActorRole {

    /**
     * Owner. Only reaches their own reservations, and cannot even tell
     * someone else's reservation apart from a nonexistent one.
     */
    CUSTOMER,

    /**
     * Internal operations and partners. Can query and operate on other users'
     * reservations; every time it does, it is recorded in the audit log.
     */
    BACKOFFICE
}
