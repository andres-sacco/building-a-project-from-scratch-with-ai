package com.twa.reservations.infrastructure.adapter.out.outbox;

import com.twa.reservations.application.outbox.OutboxFailure;
import com.twa.reservations.application.outbox.OutboxMessage;
import com.twa.reservations.application.outbox.OutboxStatus;
import com.twa.reservations.application.port.out.EventOutboxPort;
import com.twa.reservations.domain.event.DomainEvent;
import com.twa.reservations.infrastructure.adapter.out.messaging.DomainEventPayloadMapper;
import com.twa.reservations.infrastructure.config.OutboxProperties;
import com.twa.reservations.infrastructure.jdbc.Utc;
import com.twa.reservations.infrastructure.logging.LogFields;
import com.twa.reservations.infrastructure.security.OpsActor;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.support.DataAccessUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Durable outbox on top of PostgreSQL.
 *
 * <p>It replaces the in-memory stub, which had two problems that no amount of
 * care in the code could fix: pending messages were lost if the process
 * crashed, and with several instances each one had its own outbox.
 *
 * <h2>{@code enqueue} is truly transactional</h2>
 * It is an {@code INSERT} with {@code JdbcTemplate}, so it takes part in the
 * use case transaction without doing anything special. That fixes the opposite
 * problem to the one the stub documented: it is not that an event gets lost,
 * it is that a <em>phantom</em> one is no longer emitted. Two concurrent
 * confirmations where one loses the optimistic conflict no longer leave two
 * events, because the loser's {@code INSERT} goes away with its rollback.
 *
 * <h2>{@code pollPending} claims, it does not just read</h2>
 * A single statement does both things: the {@code SELECT ... FOR UPDATE SKIP
 * LOCKED} picks and the {@code UPDATE} marks. {@code SKIP LOCKED} is what lets
 * N instances dispatch in parallel without a distributed lock: each one takes
 * a disjoint subset and none waits for the other. It runs in its own
 * transaction ({@code REQUIRES_NEW}) because the claim has to be committed
 * before trying to publish; if it lived in the caller's transaction, a later
 * failure would undo it and the message would become available again while it
 * is still being sent.
 *
 * <p>An explicit claim is a prerequisite of the replay endpoint: without it,
 * the endpoint and the relay would take the same message and publish it twice.
 *
 * <h2>Retries are not hot</h2>
 * {@code markFailed} schedules {@code next_attempt_at} with exponential backoff
 * and jitter, and {@code pollPending} filters on that column. Before, the five
 * attempts were used up in twenty seconds against a destination that was still
 * down, so a half-minute blip sent the whole outbox to the dead letter.
 */
public class JdbcEventOutbox implements EventOutboxPort, OutboxAdmin {

    private static final Logger log = LoggerFactory.getLogger(JdbcEventOutbox.class);

    /** Same key the HTTP filter uses: the correlation id is taken from the MDC. */
    private static final String MDC_CORRELATION_ID = "correlationId";

    private static final String INSERT = """
            INSERT INTO outbox_message
                (id, type, schema_version, subject, payload, correlation_id,
                 occurred_at, enqueued_at, status, attempts, next_attempt_at)
            VALUES (?, ?, ?, ?, ?::jsonb, ?, ?, ?, 'PENDING', 0, ?)
            """;

    /**
     * Atomic claim.
     *
     * <p>Eligible: the {@code PENDING} ones whose wait has elapsed and the
     * {@code IN_FLIGHT} ones whose lease expired (those are the ones left by a
     * process that died between the claim and the publication).
     *
     * <p>{@code ORDER BY sequence} inside the subselect: the relay delivers in
     * the order in which the facts happened.
     */
    private static final String CLAIM = """
            UPDATE outbox_message SET status = 'IN_FLIGHT', claimed_at = ?
            WHERE id IN (
                SELECT id FROM outbox_message
                WHERE next_attempt_at <= ?
                  AND (status = 'PENDING' OR (status = 'IN_FLIGHT' AND claimed_at < ?))
                ORDER BY sequence
                LIMIT ?
                FOR UPDATE SKIP LOCKED
            )
            RETURNING id, type, schema_version, subject, sequence, payload,
                      correlation_id, occurred_at, enqueued_at, attempts, status
            """;

    /**
     * The probe claim: a single one, <strong>at random</strong>.
     *
     * <p>{@code ORDER BY random()} and not {@code ORDER BY sequence} on purpose.
     * The half-open circuit probe fires over and over during the whole outage;
     * with the natural order it would always be the same message taking the
     * risk, and with a small backlog that message is the oldest and the most
     * important one. Spreading the risk among the pending ones is what prevents
     * the circuit recovery from being paid for with one specific notification.
     */
    private static final String CLAIM_PROBE = """
            UPDATE outbox_message SET status = 'IN_FLIGHT', claimed_at = ?
            WHERE id = (
                SELECT id FROM outbox_message
                WHERE next_attempt_at <= ?
                  AND (status = 'PENDING' OR (status = 'IN_FLIGHT' AND claimed_at < ?))
                ORDER BY random()
                LIMIT 1
                FOR UPDATE SKIP LOCKED
            )
            RETURNING id, type, schema_version, subject, sequence, payload,
                      correlation_id, occurred_at, enqueued_at, attempts, status
            """;

    private static final RowMapper<OutboxMessage> MESSAGE_MAPPER = (rs, row) -> new OutboxMessage(
            rs.getString("id"),
            rs.getString("type"),
            rs.getInt("schema_version"),
            rs.getString("subject"),
            rs.getLong("sequence"),
            rs.getString("payload"),
            rs.getString("correlation_id"),
            Utc.read(rs, "occurred_at"),
            Utc.read(rs, "enqueued_at"),
            rs.getInt("attempts"),
            OutboxStatus.valueOf(rs.getString("status")));

    private final JdbcTemplate jdbcTemplate;
    private final DomainEventPayloadMapper payloadMapper;
    private final OutboxProperties properties;
    private final Clock clock;

    public JdbcEventOutbox(
            JdbcTemplate jdbcTemplate,
            DomainEventPayloadMapper payloadMapper,
            OutboxProperties properties,
            Clock clock) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
        this.payloadMapper = Objects.requireNonNull(payloadMapper);
        this.properties = Objects.requireNonNull(properties);
        this.clock = Objects.requireNonNull(clock);
    }

    // -----------------------------------------------------------------
    // EventOutboxPort
    // -----------------------------------------------------------------

    @Override
    public void enqueue(Collection<DomainEvent> events) {
        Objects.requireNonNull(events, "Events are required");
        if (events.isEmpty()) {
            return;
        }
        Instant now = clock.instant();
        // The correlation id is taken here, on the request thread: the relay
        // runs on another thread and at another time, so if it is not captured
        // now the trace breaks right at the jump to async.
        String correlationId = MDC.get(MDC_CORRELATION_ID);

        for (DomainEvent event : events) {
            jdbcTemplate.update(
                    INSERT,
                    UUID.randomUUID(),
                    event.eventType(),
                    payloadMapper.schemaVersion(event),
                    event.reservationId().toString(),
                    // Serialized HERE, inside the use case transaction: what
                    // gets published will be exactly what happened, even if the
                    // code changes between enqueueing and dispatching.
                    payloadMapper.toPayload(event),
                    correlationId,
                    Utc.param(event.occurredAt()),
                    Utc.param(now),
                    Utc.param(now));
        }
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public List<OutboxMessage> pollPending(int maxMessages) {
        if (maxMessages <= 0) {
            throw new IllegalArgumentException("maxMessages must be positive");
        }
        Instant now = clock.instant();
        java.time.LocalDateTime nowUtc = Utc.param(now);
        java.time.LocalDateTime leaseLimit = Utc.param(now.minus(properties.claimLease()));
        List<OutboxMessage> claimed =
                jdbcTemplate.query(CLAIM, MESSAGE_MAPPER, nowUtc, nowUtc, leaseLimit, maxMessages);
        // The ORDER BY of the subselect decides WHICH ones are claimed, not the
        // order they come back in: the RETURNING of an UPDATE returns them in
        // the order the engine touched them. They are re-sorted here because
        // the relay relies on this order so as not to send a message of a
        // reservation ahead of a previous message that has not gone out yet.
        return claimed.stream()
                .sorted(Comparator.comparingLong(OutboxMessage::sequence))
                .toList();
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public List<OutboxMessage> pollProbe() {
        Instant now = clock.instant();
        java.time.LocalDateTime nowUtc = Utc.param(now);
        java.time.LocalDateTime leaseLimit = Utc.param(now.minus(properties.claimLease()));
        return jdbcTemplate.query(CLAIM_PROBE, MESSAGE_MAPPER, nowUtc, nowUtc, leaseLimit);
    }

    /**
     * {@inheritDoc}
     *
     * <p>The {@code AND status = 'IN_FLIGHT'} is not defensive, it is
     * corrective. Without it (as it was) the mark does not check that the claim
     * is still ours, and with a lease that can expire in the middle of a batch,
     * another instance re-claims a message still in flight. The consumer
     * deduplication absorbs the double publication; what it does not absorb is
     * the first instance's late {@code markFailed} returning to {@code PENDING}
     * a message the second one already dispatched (endless resending), and
     * {@code attempts} being counted twice, speeding up its arrival at the dead
     * letter.
     */
    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markDispatched(String messageId) {
        Objects.requireNonNull(messageId, "messageId is required");
        int updated = jdbcTemplate.update("""
                UPDATE outbox_message
                   SET status = 'DISPATCHED', attempts = attempts + 1,
                       claimed_at = NULL, last_error = NULL
                 WHERE id = ?::uuid AND status = 'IN_FLIGHT'
                """, messageId);
        if (updated == 0) {
            log.warn("Message {} was no longer claimed by this relay: not marking it as dispatched", messageId);
        }
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markFailed(String messageId, String error, OutboxFailure failure) {
        Objects.requireNonNull(messageId, "messageId is required");
        Objects.requireNonNull(failure, "Failure classification is required");

        Instant now = clock.instant();
        Attempt attempt = currentAttempt(messageId);
        if (attempt == null) {
            log.warn("Tried to mark message {} as failed, but it is no longer in the outbox", messageId);
            return;
        }
        if (attempt.status() != OutboxStatus.IN_FLIGHT) {
            // The claim expired and someone else took it (or already dispatched
            // it). Counting the attempt now would count it twice.
            log.warn(
                    "Message {} is in {} and not in IN_FLIGHT: the claim is no longer ours",
                    messageId,
                    attempt.status());
            return;
        }
        int attempts = attempt.attempts() + 1;

        String reason = deadLetterReason(failure, attempts, attempt.enqueuedAt(), now);
        if (reason != null) {
            log.error(
                    "Message {} ({}) goes to the producer dead letter: {}. Last error: {}",
                    messageId,
                    attempt.type(),
                    reason,
                    error);
            jdbcTemplate.update("""
                    UPDATE outbox_message
                       SET status = 'FAILED', attempts = ?, claimed_at = NULL,
                           failed_at = ?, last_error = ?
                     WHERE id = ?::uuid AND status = 'IN_FLIGHT'
                    """, attempts, Utc.param(now), trim(error), messageId);
            return;
        }

        Instant nextAttempt = now.plus(backoff(attempts));
        int updated = jdbcTemplate.update("""
                UPDATE outbox_message
                   SET status = 'PENDING', attempts = ?, claimed_at = NULL,
                       next_attempt_at = ?, last_error = ?
                 WHERE id = ?::uuid AND status = 'IN_FLIGHT'
                """, attempts, Utc.param(nextAttempt), trim(error), messageId);
        if (updated == 0) {
            log.warn("Message {} was no longer claimed by this relay: the failed attempt is not counted", messageId);
        }
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void release(Collection<String> messageIds) {
        Objects.requireNonNull(messageIds, "Ids are required");
        if (messageIds.isEmpty()) {
            return;
        }
        // Without touching 'attempts': these messages did not fail, they are
        // only waiting for the previous message of their reservation to go out.
        // Spending an attempt on them would bring them closer to the dead
        // letter over someone else's problem.
        for (String messageId : messageIds) {
            jdbcTemplate.update("""
                    UPDATE outbox_message SET status = 'PENDING', claimed_at = NULL
                     WHERE id = ?::uuid AND status = 'IN_FLIGHT'
                    """, messageId);
        }
    }

    // -----------------------------------------------------------------
    // OutboxAdmin
    // -----------------------------------------------------------------

    @Override
    public OutboxStats stats() {
        // One query and not four: the metrics collector scrapes every few
        // seconds and these counts go through the partial index.
        return jdbcTemplate.queryForObject("""
                SELECT count(*) FILTER (WHERE status IN ('PENDING', 'IN_FLIGHT'))  AS pending,
                       count(*) FILTER (WHERE status = 'FAILED')                   AS dead,
                       count(*) FILTER (WHERE status = 'DISPATCHED')               AS dispatched,
                       min(enqueued_at) FILTER (WHERE status IN ('PENDING', 'IN_FLIGHT')) AS oldest
                  FROM outbox_message
                """, (rs, row) -> {
            Instant oldest = Utc.read(rs, "oldest");
            Duration lag = oldest == null ? Duration.ZERO : Duration.between(oldest, clock.instant());
            return new OutboxStats(
                    rs.getLong("pending"),
                    rs.getLong("dead"),
                    lag.isNegative() ? Duration.ZERO : lag,
                    rs.getLong("dispatched"));
        });
    }

    @Override
    public List<DeadOutboxMessage> deadLetter(int limit) {
        int capped = Math.clamp(limit, 1, 500);
        return jdbcTemplate.query(
                """
                SELECT id, type, subject, sequence, attempts, enqueued_at, failed_at, last_error
                  FROM outbox_message
                 WHERE status = 'FAILED'
                 ORDER BY failed_at DESC
                 LIMIT ?
                """,
                (rs, row) -> new DeadOutboxMessage(
                        rs.getString("id"),
                        rs.getString("type"),
                        rs.getString("subject"),
                        rs.getLong("sequence"),
                        rs.getInt("attempts"),
                        Utc.read(rs, "enqueued_at"),
                        Utc.read(rs, "failed_at"),
                        rs.getString("last_error")),
                capped);
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean replay(String messageId) {
        Objects.requireNonNull(messageId, "messageId is required");
        int updated = jdbcTemplate.update(RESET_DEAD + " AND id = ?::uuid", Utc.param(clock.instant()), messageId);
        if (updated > 0) {
            // With the actor. It is a human write on production data, and
            // without who did it there is no way to reconstruct after an
            // incident who requeued what (finding 25).
            log.atInfo()
                    .addKeyValue(LogFields.EVENT, LogFields.OUTBOX_REQUEUED)
                    .addKeyValue(LogFields.MESSAGE_ID, messageId)
                    .addKeyValue(LogFields.COUNT, 1)
                    .addKeyValue(LogFields.ACTOR, OpsActor.current())
                    .log("Message requeued from the producer dead letter");
        }
        return updated > 0;
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int replayAll() {
        int updated = jdbcTemplate.update(RESET_DEAD, Utc.param(clock.instant()));
        log.atInfo()
                .addKeyValue(LogFields.EVENT, LogFields.OUTBOX_REQUEUED)
                .addKeyValue(LogFields.COUNT, updated)
                .addKeyValue(LogFields.ACTOR, OpsActor.current())
                .log("Messages requeued from the producer dead letter");
        return updated;
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int purgeDispatchedBefore(Instant limit) {
        Objects.requireNonNull(limit, "Limit is required");
        return jdbcTemplate.update(
                "DELETE FROM outbox_message WHERE status = 'DISPATCHED' AND enqueued_at < ?", Utc.param(limit));
    }

    /**
     * Requeue: zero attempts and eligible right away.
     *
     * <p>Attempts are reset because the replay happens <em>after</em> fixing the
     * cause: starting with the counter used up would send it back to the dead
     * letter at the first hiccup.
     */
    private static final String RESET_DEAD = """
            UPDATE outbox_message
               SET status = 'PENDING', attempts = 0, next_attempt_at = ?,
                   claimed_at = NULL, failed_at = NULL
             WHERE status = 'FAILED'
            """;

    // -----------------------------------------------------------------
    // Retries
    // -----------------------------------------------------------------

    /** @return the reason the message dies, or {@code null} if it is retried */
    private String deadLetterReason(OutboxFailure failure, int attempts, Instant enqueuedAt, Instant now) {
        if (failure == OutboxFailure.PERMANENT) {
            return "permanent failure, not retried";
        }
        if (attempts >= properties.maxAttempts()) {
            return "used up the %d attempts".formatted(properties.maxAttempts());
        }
        Duration age = Duration.between(enqueuedAt, now);
        if (age.compareTo(properties.retryCeiling()) > 0) {
            return "has been retrying for %d min and exceeds the ceiling of %d min"
                    .formatted(age.toMinutes(), properties.retryCeiling().toMinutes());
        }
        return null;
    }

    /**
     * Exponential wait with full jitter.
     *
     * <p>The jitter is drawn over the whole interval and not as a percentage of
     * the value: that is what truly decorrelates N instances that failed at the
     * same time against the same downed destination, instead of leaving them
     * all retrying together with a negligible deviation.
     */
    private Duration backoff(int attempts) {
        long initialMillis = properties.initialBackoff().toMillis();
        long maxMillis = properties.maxBackoff().toMillis();
        int exponent = Math.min(attempts - 1, 32);
        long exponential = Math.min(maxMillis, initialMillis * (1L << exponent));
        // Never less than the initial backoff: with pure jitter, a low draw would
        // leave the retry almost hot, which is what we are avoiding.
        long jittered =
                initialMillis + ThreadLocalRandom.current().nextLong(Math.max(1L, exponential - initialMillis + 1L));
        return Duration.ofMillis(Math.min(maxMillis, jittered));
    }

    private Attempt currentAttempt(String messageId) {
        return DataAccessUtils.singleResult(jdbcTemplate.query(
                """
                SELECT type, attempts, enqueued_at, status FROM outbox_message WHERE id = ?::uuid
                """,
                (rs, row) -> new Attempt(
                        rs.getString("type"),
                        rs.getInt("attempts"),
                        Utc.read(rs, "enqueued_at"),
                        OutboxStatus.valueOf(rs.getString("status"))),
                messageId));
    }

    /** The column is {@code VARCHAR(500)}: a whole stack trace does not fit and adds nothing. */
    private static String trim(String error) {
        if (error == null) {
            return null;
        }
        return error.length() <= 500 ? error : error.substring(0, 497) + "...";
    }

    private record Attempt(String type, int attempts, Instant enqueuedAt, OutboxStatus status) {}
}
