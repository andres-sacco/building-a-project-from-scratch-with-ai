package com.twa.reservations.application.outbox;

import java.time.Instant;
import java.util.Objects;

/**
 * Fact waiting to be published, as it is stored in the outbox.
 *
 * <p>It is the record of the <em>transactional outbox</em> pattern: the use
 * case saves the reservation and enqueues the event in the same transactional
 * resource, and a separate process publishes it. That way no notification is
 * lost because of a destination failure, and nothing is notified that was
 * later rolled back.
 *
 * <h2>Why the payload travels serialized and not as a {@code DomainEvent}</h2>
 * The {@code data} of the message is serialized <b>when it is enqueued</b>,
 * inside the transaction of the use case. Three consequences, all intended:
 * <ul>
 *   <li>what is published is exactly what happened, even if the code changes
 *       between enqueueing and dispatching;</li>
 *   <li>the relay forwards bytes and does not need to know the event types:
 *       adding a fifth fact does not touch it;</li>
 *   <li>there is no need to deserialize a sealed hierarchy back from the database.</li>
 * </ul>
 * For the application the {@code payload} is opaque JSON. It does not drag
 * along any broker or Jackson class: it is a {@code String}.
 *
 * @param id            idempotency key of the message. It is the PK of the row and
 *                      travels in the envelope: it is <b>stable across retries</b>,
 *                      which is what lets the consumer deduplicate
 * @param type          stable name of the fact; also the routing key
 * @param schemaVersion major version of the payload schema
 * @param subject       entity it refers to (reservation id). It is the scope of
 *                      the ordering
 * @param sequence      monotonically increasing order, assigned by the storage
 * @param payload       the {@code data} of the message, already serialized
 * @param correlationId trace of the request that originated it; it can be null
 *                      (the event may have come from a job, not from a {@code POST})
 * @param occurredAt    when the fact happened, not when it is sent
 * @param enqueuedAt    when it was enqueued; with {@code now} it gives the outbox lag
 * @param attempts      publishing attempts already made
 * @param status        current state
 */
public record OutboxMessage(
        String id,
        String type,
        int schemaVersion,
        String subject,
        long sequence,
        String payload,
        String correlationId,
        Instant occurredAt,
        Instant enqueuedAt,
        int attempts,
        OutboxStatus status) {

    public OutboxMessage {
        Objects.requireNonNull(id, "id is required");
        Objects.requireNonNull(type, "type is required");
        Objects.requireNonNull(subject, "subject is required");
        Objects.requireNonNull(payload, "payload is required");
        Objects.requireNonNull(occurredAt, "occurredAt is required");
        Objects.requireNonNull(enqueuedAt, "enqueuedAt is required");
        Objects.requireNonNull(status, "status is required");
        if (schemaVersion < 1) {
            throw new IllegalArgumentException("schemaVersion must be at least 1");
        }
        if (attempts < 0) {
            throw new IllegalArgumentException("attempts cannot be negative");
        }
    }
}
