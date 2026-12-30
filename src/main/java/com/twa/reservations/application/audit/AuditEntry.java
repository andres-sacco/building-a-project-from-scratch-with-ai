package com.twa.reservations.application.audit;

import com.twa.reservations.domain.model.Email;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * One line of the audit trail: who did what to which resource, and with what
 * outcome.
 *
 * <p>What it does <b>not</b> carry matters as much as what it carries. There
 * is no correlation id, no IP, no user agent: those are transport data, and
 * the application layer does not know that HTTP exists. They are added by the
 * adapter that writes the row, which is on the side where those things make
 * sense. There is not a single piece of passenger data either: the audit
 * proves <em>who touched what</em>, it does not repeat the content, because if
 * it did it would become a second copy of the PII with its own retention
 * policy.
 *
 * @param action           the operation
 * @param actor            identity of whoever requested it
 * @param reservationId    resource reached, as an opaque string
 * @param outcome          whether it went through or was rejected
 * @param resourceVersion  resulting version of the resource, when the operation wrote
 * @param occurredAt       instant, from the injected clock and not from the database
 */
public record AuditEntry(
        AuditAction action,
        Email actor,
        String reservationId,
        AuditOutcome outcome,
        Optional<Long> resourceVersion,
        Instant occurredAt) {

    public AuditEntry {
        Objects.requireNonNull(action, "The action is required");
        Objects.requireNonNull(actor, "The actor is required");
        Objects.requireNonNull(reservationId, "The resource is required");
        Objects.requireNonNull(outcome, "The outcome is required");
        Objects.requireNonNull(
                resourceVersion, "The version is required (use Optional.empty() if the operation did not write)");
        Objects.requireNonNull(occurredAt, "The instant is required");
    }

    /** Operation that went through and left the resource at {@code version}. */
    public static AuditEntry allowed(
            AuditAction action, Email actor, String reservationId, long version, Instant occurredAt) {
        return new AuditEntry(action, actor, reservationId, AuditOutcome.ALLOWED, Optional.of(version), occurredAt);
    }

    /** Rejected attempt. There is no version: nothing was written. */
    public static AuditEntry denied(AuditAction action, Email actor, String reservationId, Instant occurredAt) {
        return new AuditEntry(action, actor, reservationId, AuditOutcome.DENIED, Optional.empty(), occurredAt);
    }
}
