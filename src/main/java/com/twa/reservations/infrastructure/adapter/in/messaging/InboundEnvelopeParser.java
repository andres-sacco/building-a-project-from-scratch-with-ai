package com.twa.reservations.infrastructure.adapter.in.messaging;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.twa.reservations.application.exception.UnprocessableEventException;
import com.twa.reservations.application.port.in.InboundEvent;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Objects;
import org.springframework.amqp.core.Message;

/**
 * AMQP message → {@link InboundEvent}.
 *
 * <p>All deserialization lives here, at the edge, and on the other side of
 * {@code parse} there is no Jackson or broker class at all. That is what lets
 * us test the consumption logic without starting a broker.
 *
 * <h2>Tolerant reader</h2>
 * It ignores the fields it does not know and does not fail on a missing
 * optional. This is the rule that makes adding a field to the envelope or to
 * {@code data} a compatible change: a strict consumer turns every addition by
 * the producer into a coordinated outage.
 *
 * <p>What <b>is</b> required are the five fields without which nothing can be
 * done: {@code messageId} (it cannot be deduplicated), {@code type} (we do not
 * know what happened), {@code subject} (we do not know which reservation),
 * {@code data.userId} (we do not know whom to notify) and {@code occurredAt}
 * (we cannot decide whether the fact is still worth acting on). Their absence
 * is a permanent failure, not something to retry.
 *
 * <p>The body is the contract; the AMQP properties are a mirror. The body is
 * read and the properties are used as a fallback only for what may be missing,
 * which is exactly the order of precedence the contract sets.
 */
public class InboundEnvelopeParser {

    private final ObjectMapper objectMapper;

    public InboundEnvelopeParser(ObjectMapper objectMapper) {
        this.objectMapper = Objects.requireNonNull(objectMapper);
    }

    public InboundEvent parse(Message message) {
        Objects.requireNonNull(message, "The message is required");

        JsonNode envelope;
        try {
            envelope = objectMapper.readTree(message.getBody());
        } catch (Exception e) {
            // A body that is not JSON is not fixed by retrying.
            throw new UnprocessableEventException("The message body is not valid JSON", e);
        }
        if (!envelope.isObject()) {
            throw new UnprocessableEventException("The message body is not a JSON object");
        }

        JsonNode data = envelope.path("data");
        String messageId =
                required(envelope, "messageId", message.getMessageProperties().getMessageId());
        String type = required(envelope, "type", message.getMessageProperties().getType());
        String subject = required(envelope, "subject", null);
        String userId = text(data, "userId");
        if (userId == null) {
            throw new UnprocessableEventException(
                    "Message %s has no 'data.userId': there is no one to notify".formatted(messageId));
        }

        return new InboundEvent(
                messageId,
                type,
                envelope.path("version").asInt(1),
                envelope.path("source").asText(""),
                subject,
                envelope.path("sequence").asLong(-1L),
                userId,
                instant(envelope, messageId),
                // Optional: the fact may come from a job and not from an HTTP request.
                text(envelope, "correlationId"));
    }

    private static Instant instant(JsonNode envelope, String messageId) {
        String value = text(envelope, "occurredAt");
        if (value == null) {
            throw new UnprocessableEventException("Message %s has no 'occurredAt'".formatted(messageId));
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException e) {
            throw new UnprocessableEventException(
                    "The 'occurredAt' of message %s is not RFC 3339: '%s'".formatted(messageId, value), e);
        }
    }

    private static String required(JsonNode envelope, String field, String fallback) {
        String value = text(envelope, field);
        if (value != null) {
            return value;
        }
        if (fallback != null && !fallback.isBlank()) {
            return fallback;
        }
        throw new UnprocessableEventException("The message has no '%s'".formatted(field));
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (value.isMissingNode() || value.isNull()) {
            return null;
        }
        String text = value.asText();
        return text.isBlank() ? null : text;
    }
}
