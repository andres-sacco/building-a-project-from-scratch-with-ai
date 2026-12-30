package com.twa.reservations.application.port.out;

import com.twa.reservations.application.audit.AuditEntry;

/**
 * Audit trail of the sensitive operations.
 *
 * <p>It is a port and not a logger for a concrete reason: the record has to be
 * written <b>in the same transaction</b> as the change it describes. A log to
 * a file or to an observability SaaS does not have that guarantee (the record
 * can be lost while the change stays, or the other way around), and in a
 * dispute with a passenger or an airline that is exactly what is useless.
 * With a port, who writes and where is an infrastructure decision; that it is
 * written together with the change is a design decision.
 *
 * <p>The implementation is append-only: nobody updates or deletes an audit
 * line, and that is enforced in the database and not by the adapter's good
 * intentions.
 */
public interface AuditTrailPort {

    /**
     * Records the entry. It takes part in the current transaction: if the use
     * case rolls back, the record goes with it, and that is correct (there was
     * no change to audit).
     */
    void record(AuditEntry entry);
}
