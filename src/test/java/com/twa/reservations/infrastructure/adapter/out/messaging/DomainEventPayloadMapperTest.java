package com.twa.reservations.infrastructure.adapter.out.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.twa.reservations.domain.event.DomainEvent;
import com.twa.reservations.domain.event.ReservationCancelled;
import com.twa.reservations.domain.event.ReservationConfirmed;
import com.twa.reservations.domain.event.ReservationCreated;
import com.twa.reservations.domain.event.ReservationModified;
import com.twa.reservations.domain.model.Reservation;
import com.twa.reservations.support.TestFixtures;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The payload contract, on the side this repository emits.
 *
 * <p>It is the messaging equivalent of {@code OpenApiContractTest}: a field
 * that disappears from the payload breaks the build instead of breaking the
 * consumer in production.
 */
@DisplayName("DomainEventPayloadMapper (payload contract)")
class DomainEventPayloadMapperTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final DomainEventPayloadMapper mapper = new DomainEventPayloadMapper(objectMapper);

    private static Reservation reservation() {
        return TestFixtures.storedReservation(3L);
    }

    private static Stream<DomainEvent> allEventTypes() {
        return Stream.of(
                ReservationCreated.of(reservation()),
                ReservationConfirmed.of(reservation()),
                ReservationModified.of(reservation(), TestFixtures.connectingItinerary()),
                ReservationCancelled.of(reservation()));
    }

    private JsonNode payloadOf(DomainEvent event) throws Exception {
        return objectMapper.readTree(mapper.toPayload(event));
    }

    // -----------------------------------------------------------------
    // What has to travel
    // -----------------------------------------------------------------

    @ParameterizedTest
    @MethodSource("allEventTypes")
    @DisplayName("the four types carry the reservation, the recipient and the itinerary")
    void everyTypeCarriesTheCommonFields(DomainEvent event) throws Exception {
        JsonNode payload = payloadOf(event);

        assertThat(payload.path("reservationId").asText()).isEqualTo("10");
        assertThat(payload.path("userId").asText()).isEqualTo("1");
        JsonNode itinerary = payload.path("itinerary");
        assertThat(itinerary.path("origin").asText()).isEqualTo("EZE");
        assertThat(itinerary.path("destination").asText()).isEqualTo("SCL");
        assertThat(itinerary.path("firstDeparture").asText()).isNotBlank();
        assertThat(itinerary.path("segmentCount").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("the creation carries the passenger count")
    void createdCarriesThePassengerCount() throws Exception {
        assertThat(payloadOf(ReservationCreated.of(reservation()))
                        .path("passengerCount")
                        .asInt())
                .isEqualTo(1);
    }

    @Test
    @DisplayName("the modification carries the previous itinerary as well as the new one")
    void modifiedCarriesThePreviousItinerary() throws Exception {
        JsonNode payload = payloadOf(ReservationModified.of(reservation(), TestFixtures.connectingItinerary()));

        // Without this the consumer can only say "your reservation changed"
        // and not "your flight moved from the 12th to the 14th"; and it cannot
        // rebuild it by asking us, because the previous state no longer exists.
        assertThat(payload.path("previousItinerary").path("destination").asText())
                .isEqualTo("MAD");
        assertThat(payload.path("previousItinerary").path("segmentCount").asInt())
                .isEqualTo(2);
        assertThat(payload.path("itinerary").path("destination").asText()).isEqualTo("SCL");
    }

    @ParameterizedTest
    @MethodSource("allEventTypes")
    @DisplayName("the amount travels as a string, not as a number")
    void priceTravelsAsAString(DomainEvent event) throws Exception {
        JsonNode amount = payloadOf(event).path("itinerary").path("price").path("amount");

        // A consumer that parses JSON into a double would lose precision. It is
        // the same reason why Money uses BigDecimal.
        assertThat(amount.isTextual()).isTrue();
        assertThat(amount.asText()).isEqualTo("1250.50");
        assertThat(payloadOf(event)
                        .path("itinerary")
                        .path("price")
                        .path("currency")
                        .asText())
                .isEqualTo("USD");
    }

    @ParameterizedTest
    @MethodSource("allEventTypes")
    @DisplayName("ids travel as strings even though they are BIGSERIAL in the database")
    void idsTravelAsStrings(DomainEvent event) throws Exception {
        JsonNode payload = payloadOf(event);

        assertThat(payload.path("reservationId").isTextual()).isTrue();
        assertThat(payload.path("userId").isTextual()).isTrue();
    }

    // -----------------------------------------------------------------
    // What must NOT travel
    // -----------------------------------------------------------------

    /**
     * The non-negotiable restriction: no passenger document, no email, no
     * name, no payment data. The recipient is identified by internal id and
     * the notification system resolves the contact, which is its own data.
     */
    @ParameterizedTest
    @MethodSource("allEventTypes")
    @DisplayName("no sensitive data travels in the message")
    void carriesNoSensitiveData(DomainEvent event) {
        String payload = mapper.toPayload(event);

        assertThat(payload)
                .doesNotContain(TestFixtures.USER_EMAIL)
                .doesNotContain("@")
                // Passenger document from the fixtures.
                .doesNotContain("30123456")
                .doesNotContain("Ana")
                .doesNotContain("Pérez")
                .doesNotContainIgnoringCase("email")
                .doesNotContainIgnoringCase("document")
                .doesNotContainIgnoringCase("passport")
                .doesNotContainIgnoringCase("card");
    }

    @ParameterizedTest
    @MethodSource("allEventTypes")
    @DisplayName("the payload only has the contract keys")
    void hasOnlyTheContractKeys(DomainEvent event) throws Exception {
        List<String> keys = new java.util.ArrayList<>();
        payloadOf(event).fieldNames().forEachRemaining(keys::add);

        // Allowlist and not denylist: a new field added without thinking
        // breaks the test, and that is exactly the moment to ask whether it
        // is personal data.
        assertThat(keys).isSubsetOf("reservationId", "userId", "passengerCount", "itinerary", "previousItinerary");
    }

    // -----------------------------------------------------------------
    // Schema version
    // -----------------------------------------------------------------

    @ParameterizedTest
    @MethodSource("allEventTypes")
    @DisplayName("the four types declare schema version 1")
    void everyTypeDeclaresSchemaVersionOne(DomainEvent event) {
        assertThat(mapper.schemaVersion(event)).isEqualTo(1);
    }

    /**
     * The mapper's {@code switch} is exhaustive with no {@code default} and
     * over a sealed interface: if a fifth fact shows up tomorrow, the compiler
     * flags the mapper as needing an update. This test pins down that the list
     * of permitted types is the one the contract documents, so adding one
     * also forces you to come through here.
     */
    @Test
    @DisplayName("the sealed hierarchy has exactly the four types of the contract")
    void theSealedHierarchyHasExactlyTheFourDocumentedTypes() {
        assertThat(DomainEvent.class.getPermittedSubclasses())
                .containsExactlyInAnyOrder(
                        ReservationCreated.class,
                        ReservationConfirmed.class,
                        ReservationModified.class,
                        ReservationCancelled.class);
        assertThat(allEventTypes().map(DomainEvent::eventType).toList())
                .containsExactly(
                        "reservation.created",
                        "reservation.confirmed",
                        "reservation.modified",
                        "reservation.cancelled");
    }

    @Test
    @DisplayName("the payload can be read back: it is valid JSON")
    void payloadIsReadableBack() throws Exception {
        assertThat(mapper.parse(mapper.toPayload(ReservationCreated.of(reservation()))))
                .isNotNull();
    }
}
