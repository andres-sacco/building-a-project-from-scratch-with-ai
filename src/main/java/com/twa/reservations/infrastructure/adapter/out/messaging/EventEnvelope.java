package com.twa.reservations.infrastructure.adapter.out.messaging;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.twa.reservations.application.outbox.OutboxMessage;
import java.time.Instant;
import java.util.Objects;

/**
 * The message envelope: the serialized contract.
 *
 * <p>It lives in infrastructure because it is a transport shape, not a business
 * concept. Domain events do not change shape depending on where they go out:
 * the {@code messageId}, the {@code sequence} and the schema version are built
 * here from the outbox row.
 *
 * <p>The body is the contract; the AMQP properties are a <b>mirror</b> of the
 * same values, so the broker tools and the consumer deduplicator do not have
 * to parse the body. That is what lets a move to another broker leave the
 * contract untouched.
 *
 * @param messageId     <b>idempotency key.</b> It is the PK of the outbox row
 *                      and it is stable across retries: republishing the same
 *                      message does not change the id. Without it the
 *                      consumer cannot deduplicate anything, however well
 *                      written it is
 * @param type          what happened. It is also the routing key
 * @param version       major version of the {@code data} schema
 * @param source        who emitted it. It tells environments apart and keeps a
 *                      staging message from being processed as production
 * @param subject       entity it refers to. It is the scope of the ordering
 * @param sequence      <b>order.</b> Monotonically increasing and coming from
 *                      the database, not from a wall clock that can go
 *                      backwards between instances
 * @param occurredAt    when the fact happened. <b>Not</b> when it was sent
 * @param publishedAt   when it went out. The difference with
 *                      {@code occurredAt} is the outbox lag
 * @param correlationId links the event to the logs of the request that
 *                      originated it
 * @param data          the payload, as it was serialized when enqueued
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonPropertyOrder({
    "messageId",
    "type",
    "version",
    "source",
    "subject",
    "sequence",
    "occurredAt",
    "publishedAt",
    "correlationId",
    "data"
})
public record EventEnvelope(
        String messageId,
        String type,
        int version,
        String source,
        String subject,
        long sequence,
        Instant occurredAt,
        Instant publishedAt,
        String correlationId,
        com.fasterxml.jackson.databind.JsonNode data) {

    public EventEnvelope {
        Objects.requireNonNull(messageId, "messageId is required");
        Objects.requireNonNull(type, "type is required");
        Objects.requireNonNull(subject, "subject is required");
        Objects.requireNonNull(occurredAt, "occurredAt is required");
        Objects.requireNonNull(publishedAt, "publishedAt is required");
        Objects.requireNonNull(data, "data is required");
    }

    /**
     * Builds the envelope from the outbox row.
     *
     * @param publishedAt relay clock, not the fact's
     */
    public static EventEnvelope from(
            OutboxMessage message, String source, Instant publishedAt, com.fasterxml.jackson.databind.JsonNode data) {
        return new EventEnvelope(
                message.id(),
                message.type(),
                message.schemaVersion(),
                source,
                message.subject(),
                message.sequence(),
                message.occurredAt(),
                publishedAt,
                message.correlationId(),
                data);
    }
}
