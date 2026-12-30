package com.twa.reservations.infrastructure.adapter.out.messaging;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.twa.reservations.domain.event.DomainEvent;
import com.twa.reservations.domain.event.ReservationCancelled;
import com.twa.reservations.domain.event.ReservationConfirmed;
import com.twa.reservations.domain.event.ReservationCreated;
import com.twa.reservations.domain.event.ReservationModified;
import com.twa.reservations.domain.model.ItinerarySummary;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Component;

/**
 * Domain event → JSON of the message {@code data}.
 *
 * <p>It is the only place in the system that knows the four fact types, and it
 * is in infrastructure: the domain does not know how to serialize itself. Here
 * lives the exhaustive {@code switch} over the sealed interface, which is what
 * makes adding a fifth event break the <em>build</em> and not production.
 *
 * <p>It is invoked <b>when enqueueing</b>, inside the use case transaction, and
 * not when publishing. What goes out is exactly what happened even if the code
 * changes between enqueueing and dispatching, and the relay forwards bytes
 * without knowing any event type.
 *
 * <h2>What does not travel, and is not negotiable</h2>
 * Passenger email, name and document, payment data. The recipient is
 * identified by the internal {@code userId} and the notification system
 * resolves the contact, which is its own data: an email change does not force
 * re-emitting anything.
 *
 * <p>What does travel is route and travel date, because without them the
 * consumer cannot write the message. Tied to a {@code userId} that <em>is</em>
 * personal data, so the broker is a processing system and not a pipe.
 *
 * <h2>Format details that are decisions</h2>
 * <ul>
 *   <li>{@code price.amount} travels as a <b>string</b>, not as a number: a
 *       consumer that parses JSON into a {@code double} would lose precision.
 *       It is the same reason {@code Money} uses {@code BigDecimal};</li>
 *   <li>ids travel as strings even though they are {@code BIGSERIAL} in the
 *       database, so that a future change of the id type does not break the
 *       contract.</li>
 * </ul>
 */
@Component
public class DomainEventPayloadMapper {

    /** Major version of the payload schema. It only changes on a breaking change. */
    public static final int SCHEMA_VERSION = 1;

    private final ObjectMapper objectMapper;

    public DomainEventPayloadMapper(ObjectMapper objectMapper) {
        this.objectMapper = Objects.requireNonNull(objectMapper);
    }

    /** Payload schema version of this event. */
    public int schemaVersion(DomainEvent event) {
        Objects.requireNonNull(event, "Event is required");
        // Today the four share a version. The method exists so that the day one
        // of them breaks its schema no signature has to change.
        return switch (event) {
            case ReservationCreated ignored -> SCHEMA_VERSION;
            case ReservationConfirmed ignored -> SCHEMA_VERSION;
            case ReservationModified ignored -> SCHEMA_VERSION;
            case ReservationCancelled ignored -> SCHEMA_VERSION;
        };
    }

    /** The message {@code data}, serialized. */
    public String toPayload(DomainEvent event) {
        Objects.requireNonNull(event, "Event is required");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("reservationId", event.reservationId().toString());
        data.put("userId", String.valueOf(event.userId().value()));

        // Exhaustive and without 'default': if a fifth fact shows up tomorrow,
        // the compiler flags this place. It is the only place in the system
        // where that happens, and it is on purpose.
        switch (event) {
            case ReservationCreated e -> {
                data.put("passengerCount", e.passengerCount());
                data.put("itinerary", itinerary(e.itinerary()));
            }
            case ReservationConfirmed e -> data.put("itinerary", itinerary(e.itinerary()));
            case ReservationModified e -> {
                // The previous itinerary in addition to the new one: without
                // it the consumer can only say "your reservation changed" and
                // not "your flight moved from the 12th to the 14th".
                // Rebuilding it by asking us for the previous state would be
                // impossible (it no longer exists) and would couple the
                // consumer to us again.
                data.put("previousItinerary", itinerary(e.previousItinerary()));
                data.put("itinerary", itinerary(e.itinerary()));
            }
            case ReservationCancelled e -> data.put("itinerary", itinerary(e.itinerary()));
        }

        try {
            return objectMapper.writeValueAsString(data);
        } catch (JsonProcessingException e) {
            // Permanent by nature: insisting with the same object gives the same
            // result. It goes up as an IllegalStateException and the use case
            // fails, which is correct: it is better not to create the
            // reservation than to create it with an event that can never be
            // published.
            throw new IllegalStateException("Could not serialize the payload of %s".formatted(event.eventType()), e);
        }
    }

    private static Map<String, Object> itinerary(ItinerarySummary itinerary) {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("origin", itinerary.origin().value());
        node.put("destination", itinerary.destination().value());
        node.put("firstDeparture", itinerary.firstDeparture().toString());
        node.put("segmentCount", itinerary.segmentCount());
        Map<String, Object> price = new LinkedHashMap<>();
        // String, not number: see the class javadoc.
        price.put("amount", itinerary.price().amount().toPlainString());
        price.put("currency", itinerary.price().currency());
        node.put("price", price);
        return node;
    }

    /** Reads back an already serialized payload. The consumer uses it. */
    public ObjectNode parse(String payload) throws JsonProcessingException {
        return (ObjectNode) objectMapper.readTree(payload);
    }
}
