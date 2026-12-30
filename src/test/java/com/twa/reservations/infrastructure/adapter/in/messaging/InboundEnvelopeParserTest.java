package com.twa.reservations.infrastructure.adapter.in.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.twa.reservations.application.exception.UnprocessableEventException;
import com.twa.reservations.application.port.in.InboundEvent;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;

@DisplayName("InboundEnvelopeParser")
class InboundEnvelopeParserTest {

    private static final String COMPLETE = """
            {
              "messageId": "0f7a6f2e-6b77-4a3a-9a5f-3c4a6b2f10d1",
              "type": "reservation.created",
              "version": 1,
              "source": "urn:twa:flight-reservations",
              "subject": "8421",
              "sequence": 10493,
              "occurredAt": "2026-09-23T14:05:12.481Z",
              "publishedAt": "2026-09-23T14:05:14.902Z",
              "correlationId": "3f7c2b81-5a4e-4d62-9f31-2b0c8d5e7a14",
              "data": {
                "reservationId": "8421",
                "userId": "317",
                "passengerCount": 2,
                "itinerary": {
                  "origin": "EZE", "destination": "MAD",
                  "firstDeparture": "2026-11-12T23:40:00Z", "segmentCount": 2,
                  "price": { "amount": "1843.75", "currency": "USD" }
                }
              }
            }
            """;

    private final InboundEnvelopeParser parser = new InboundEnvelopeParser(new ObjectMapper());

    private static Message message(String body) {
        return new Message(body.getBytes(StandardCharsets.UTF_8), new MessageProperties());
    }

    @Test
    @DisplayName("reads the complete envelope")
    void parsesACompleteEnvelope() {
        InboundEvent event = parser.parse(message(COMPLETE));

        assertThat(event.messageId()).isEqualTo("0f7a6f2e-6b77-4a3a-9a5f-3c4a6b2f10d1");
        assertThat(event.type()).isEqualTo("reservation.created");
        assertThat(event.schemaVersion()).isEqualTo(1);
        assertThat(event.source()).isEqualTo("urn:twa:flight-reservations");
        assertThat(event.subject()).isEqualTo("8421");
        assertThat(event.sequence()).isEqualTo(10_493L);
        assertThat(event.userId()).isEqualTo("317");
        assertThat(event.occurredAt()).isEqualTo(Instant.parse("2026-09-23T14:05:12.481Z"));
        assertThat(event.correlationId()).isEqualTo("3f7c2b81-5a4e-4d62-9f31-2b0c8d5e7a14");
    }

    /**
     * Tolerant reader: this is the rule that makes adding a field to the
     * envelope or to {@code data} a compatible change. A strict consumer turns
     * every addition by the producer into a coordinated outage.
     */
    @Test
    @DisplayName("ignores the fields it does not know")
    void ignoresUnknownFields() {
        String withExtras = COMPLETE.replace(
                "\"version\": 1,", "\"version\": 1, \"tenantId\": \"ar\", \"experiment\": { \"a\": 1 },");

        assertThat(parser.parse(message(withExtras)).type()).isEqualTo("reservation.created");
    }

    @Test
    @DisplayName("does not fail on a missing optional field")
    void toleratesMissingOptionalFields() {
        String withoutCorrelation =
                COMPLETE.replace("\"correlationId\": \"3f7c2b81-5a4e-4d62-9f31-2b0c8d5e7a14\",", "");

        assertThat(parser.parse(message(withoutCorrelation)).correlationId()).isNull();
    }

    @Test
    @DisplayName("falls back to the AMQP properties when the body has no messageId or type")
    void fallsBackToAmqpProperties() {
        String minimal = """
                {"subject": "8421", "occurredAt": "2026-09-23T14:05:12.481Z",
                 "data": {"userId": "317"}}
                """;
        MessageProperties properties = new MessageProperties();
        properties.setMessageId("from-the-property");
        properties.setType("reservation.cancelled");
        Message message = new Message(minimal.getBytes(StandardCharsets.UTF_8), properties);

        InboundEvent event = parser.parse(message);

        assertThat(event.messageId()).isEqualTo("from-the-property");
        assertThat(event.type()).isEqualTo("reservation.cancelled");
        // Without 'version' in the body, 1 is assumed: the contract added it later.
        assertThat(event.schemaVersion()).isEqualTo(1);
    }

    // -----------------------------------------------------------------
    // What counts as a permanent failure
    // -----------------------------------------------------------------

    @Test
    @DisplayName("a body that is not JSON is unprocessable")
    void rejectsNonJsonBodies() {
        assertThatThrownBy(() -> parser.parse(message("this is not json")))
                .isInstanceOf(UnprocessableEventException.class);
    }

    @Test
    @DisplayName("without messageId there is nothing to deduplicate with")
    void rejectsAMissingMessageId() {
        assertThatThrownBy(() -> parser.parse(
                        message(COMPLETE.replace("\"messageId\": \"0f7a6f2e-6b77-4a3a-9a5f-3c4a6b2f10d1\",", ""))))
                .isInstanceOf(UnprocessableEventException.class)
                .hasMessageContaining("messageId");
    }

    @Test
    @DisplayName("without userId there is no one to notify")
    void rejectsAMissingUserId() {
        assertThatThrownBy(() -> parser.parse(message(COMPLETE.replace("\"userId\": \"317\",", ""))))
                .isInstanceOf(UnprocessableEventException.class)
                .hasMessageContaining("userId");
    }

    @Test
    @DisplayName("without occurredAt we cannot decide whether the fact is still worth acting on")
    void rejectsAMissingOccurredAt() {
        assertThatThrownBy(() ->
                        parser.parse(message(COMPLETE.replace("\"occurredAt\": \"2026-09-23T14:05:12.481Z\",", ""))))
                .isInstanceOf(UnprocessableEventException.class)
                .hasMessageContaining("occurredAt");
    }

    @Test
    @DisplayName("an occurredAt that is not RFC 3339 is unprocessable")
    void rejectsAnInvalidOccurredAt() {
        assertThatThrownBy(() -> parser.parse(message(COMPLETE.replace("2026-09-23T14:05:12.481Z", "23/09/2026"))))
                .isInstanceOf(UnprocessableEventException.class)
                .hasMessageContaining("RFC 3339");
    }
}
