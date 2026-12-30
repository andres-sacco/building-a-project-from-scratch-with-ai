package com.twa.reservations.infrastructure.adapter.out.audit;

import com.twa.reservations.application.audit.AuditEntry;
import com.twa.reservations.application.audit.AuditOutcome;
import com.twa.reservations.application.port.out.AuditTrailPort;
import com.twa.reservations.infrastructure.logging.LogSanitizer;
import com.twa.reservations.infrastructure.security.CorrelationIdFilter;
import java.sql.Timestamp;
import java.util.Objects;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Writes the audit record to the {@code audit_log} table.
 *
 * <h2>Why JDBC and not JPA</h2>
 * It is an insert and nothing else: there is no aggregate, no update, no
 * navigation. A JPA entity would add a persistence context that can delay the
 * insert until the flush, and a mapping nobody is going to query from the
 * application (the audit is read with SQL, from outside). {@code
 * JdbcTemplate} takes part in the Spring transaction just like the JPA
 * repository, which is the only property that had to be kept.
 *
 * <h2>Two transactions, depending on the outcome</h2>
 * It is not an implementation detail: it is the requirement.
 *
 * <ul>
 *   <li><b>{@code ALLOWED}</b> goes in the use case transaction. The record and
 *       the change it describes have to be committed together: if the use case
 *       rolls back, there was no change to audit, and a line claiming
 *       otherwise is worse than none.</li>
 *   <li><b>{@code DENIED}</b> goes in its own transaction. The rejection
 *       <em>ends</em> in an exception (a request on someone else's reservation
 *       answers 404) and that exception rolls back: with normal propagation,
 *       the evidence of the attempt would go away together with the attempt.
 *       The record is precisely the only thing left of a request that changed
 *       nothing.</li>
 * </ul>
 *
 * <h2>What the adapter adds</h2>
 * The correlation id and the client IP. The application layer does not know
 * them (it does not know HTTP exists) and they are the two pieces of data that
 * let you go from an audit line to the logs of the request that produced it.
 */
@Repository
public class JdbcAuditTrailAdapter implements AuditTrailPort {

    private static final String RESOURCE_TYPE = "RESERVATION";

    private static final String INSERT = """
            INSERT INTO audit_log
                (recorded_at, action, outcome, actor, resource_type, resource_id,
                 resource_version, correlation_id, client_ip)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private final JdbcTemplate jdbcTemplate;

    /** Own transaction for rejections; see the class javadoc. */
    private final TransactionTemplate isolated;

    public JdbcAuditTrailAdapter(JdbcTemplate jdbcTemplate, PlatformTransactionManager transactionManager) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
        this.isolated = new TransactionTemplate(Objects.requireNonNull(transactionManager));
        this.isolated.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Override
    public void record(AuditEntry entry) {
        Objects.requireNonNull(entry, "Audit entry is required");

        if (entry.outcome() == AuditOutcome.DENIED) {
            isolated.executeWithoutResult(status -> insert(entry));
            return;
        }
        insert(entry);
    }

    private void insert(AuditEntry entry) {
        jdbcTemplate.update(
                INSERT,
                Timestamp.from(entry.occurredAt()),
                entry.action().name(),
                entry.outcome().name(),
                // The actor goes in full and unmasked: this is evidence, not an
                // observability log. The table is in the database, with its own
                // access control, and does not leave the perimeter.
                entry.actor().value(),
                RESOURCE_TYPE,
                entry.reservationId(),
                entry.resourceVersion().map(Long::intValue).orElse(null),
                mdc(CorrelationIdFilter.MDC_KEY, 64),
                mdc(CorrelationIdFilter.MDC_CLIENT_IP, 45));
    }

    /**
     * MDC value, sanitized and capped to the column length.
     *
     * <p>It can be missing: the outbox dispatcher and the tests call the use
     * cases outside an HTTP request. An audit without a correlation id still
     * proves who did what; an exception here would abort the operation it is
     * auditing.
     */
    private static String mdc(String key, int maxLength) {
        String value = MDC.get(key);
        return value == null ? null : LogSanitizer.sanitize(value, maxLength);
    }
}
