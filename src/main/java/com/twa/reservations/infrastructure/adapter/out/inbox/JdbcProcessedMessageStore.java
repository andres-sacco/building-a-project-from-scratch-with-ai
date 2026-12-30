package com.twa.reservations.infrastructure.adapter.out.inbox;

import com.twa.reservations.application.port.out.ProcessedMessagePort;
import com.twa.reservations.infrastructure.jdbc.Utc;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Consumer deduplication on top of PostgreSQL.
 *
 * <h2>The database makes the decision, not the application</h2>
 * The {@code claim} is an {@code INSERT} against a PK. The obvious alternative
 * ({@code SELECT} and then {@code INSERT}) has a race: two consumers that get
 * the same duplicate at the same time both read "not there" and both process
 * it. With the {@code INSERT} first, one wins and the other gets the
 * uniqueness violation, which is the "already applied" signal.
 *
 * <p>It uses {@code ON CONFLICT DO NOTHING} and looks at the number of affected
 * rows instead of catching {@link DuplicateKeyException}: a database exception
 * marks the transaction as <em>rollback only</em> in PostgreSQL, and the effect
 * that would come next could no longer be written.
 *
 * <p>It takes part in the use case transaction, which is what makes the
 * deduplication record and the effect commit together: if the effect fails,
 * the id is not marked as seen and the message can be retried.
 *
 * <p>JDBC and not JPA: it is an insert, a max and a delete. An entity would add
 * a persistence context that can delay the insert until the flush (exactly what
 * we do not want in a deduplication) and a mapping nobody queries.
 */
@Repository
public class JdbcProcessedMessageStore implements ProcessedMessagePort {

    private final JdbcTemplate jdbcTemplate;
    private final Clock clock;

    public JdbcProcessedMessageStore(JdbcTemplate jdbcTemplate, Clock clock) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
        this.clock = Objects.requireNonNull(clock);
    }

    @Override
    public boolean claim(String messageId, String type, String subject, long sequence) {
        Objects.requireNonNull(messageId, "messageId is required");
        int inserted = jdbcTemplate.update("""
                INSERT INTO processed_message (message_id, type, subject, sequence, processed_at)
                VALUES (?::uuid, ?, ?, ?, ?)
                ON CONFLICT (message_id) DO NOTHING
                """, messageId, type, subject, sequence, Utc.param(clock.instant()));
        return inserted == 1;
    }

    @Override
    public long lastAppliedSequence(String subject, String excludingMessageId) {
        Objects.requireNonNull(subject, "subject is required");
        Long max = jdbcTemplate.queryForObject("""
                SELECT max(sequence) FROM processed_message
                 WHERE subject = ? AND message_id <> ?::uuid
                """, Long.class, subject, excludingMessageId);
        return max == null ? Long.MIN_VALUE : max;
    }

    @Override
    public int purgeProcessedBefore(Instant limit) {
        Objects.requireNonNull(limit, "Limit is required");
        return jdbcTemplate.update("DELETE FROM processed_message WHERE processed_at < ?", Utc.param(limit));
    }
}
