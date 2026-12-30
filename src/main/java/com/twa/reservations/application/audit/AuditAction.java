package com.twa.reservations.application.audit;

/**
 * Sensitive operation that is recorded in the audit trail.
 *
 * <p>These are the operations that change the state of a reservation, plus the
 * failed attempt to reach someone else's. Successful reads are not audited on
 * purpose: one row per {@code GET} would turn the audit table into twice the
 * API traffic and into the same PII retention problem we are trying to keep
 * small. What a dispute needs is who <em>changed</em> what, and who tried to
 * get in where they should not.
 */
public enum AuditAction {
    RESERVATION_CREATED,
    RESERVATION_MODIFIED,
    RESERVATION_CANCELLED,
    RESERVATION_CONFIRMED,

    /** Someone requested a reservation that is not theirs. It is recorded even if the response is 404. */
    RESERVATION_ACCESS_DENIED
}
