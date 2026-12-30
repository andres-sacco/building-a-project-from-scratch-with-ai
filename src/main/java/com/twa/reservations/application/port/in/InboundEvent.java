package com.twa.reservations.application.port.in;

import java.time.Instant;
import java.util.Objects;

/**
 * Fact received from the transport, already translated to our own types.
 *
 * <p>It is the boundary of the inbound adapter: the consumer parses the
 * envelope (JSON, AMQP properties, headers) and hands over this. On the other
 * side there is no broker or Jackson class, which is what lets us test the use
 * case without starting a broker and change the transport without touching it.
 *
 * <p>It is not a {@code DomainEvent}: it is what <em>arrived</em>, which may be
 * duplicated, out of order, old or malformed. Turning it into a domain event
 * would mean claiming it is valid before having checked it.
 *
 * @param messageId     idempotency key; it is what makes deduplication possible
 * @param type          type of the fact
 * @param schemaVersion major version of the payload schema
 * @param source        who emitted it; it tells environments apart and prevents a
 *                      staging message from being processed as production
 * @param subject       reservation id: the scope of the ordering
 * @param sequence      monotonic order within the reservation
 * @param userId        recipient, by internal id
 * @param occurredAt    when the fact happened
 * @param correlationId trace of the request that originated it; it can be null
 */
public record InboundEvent(
        String messageId,
        String type,
        int schemaVersion,
        String source,
        String subject,
        long sequence,
        String userId,
        Instant occurredAt,
        String correlationId) {

    public InboundEvent {
        Objects.requireNonNull(messageId, "messageId is required");
        Objects.requireNonNull(type, "type is required");
        Objects.requireNonNull(subject, "subject is required");
        Objects.requireNonNull(userId, "userId is required");
        Objects.requireNonNull(occurredAt, "occurredAt is required");
    }
}
