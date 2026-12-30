package com.twa.reservations.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.twa.reservations.application.port.in.ItineraryData;
import com.twa.reservations.application.port.in.PassengerData;
import com.twa.reservations.domain.exception.InvalidAirportCodeException;
import com.twa.reservations.domain.exception.InvalidItineraryException;
import com.twa.reservations.domain.exception.InvalidMoneyException;
import com.twa.reservations.domain.exception.InvalidPassengerException;
import com.twa.reservations.domain.model.Itinerary;
import com.twa.reservations.domain.model.Passenger;
import com.twa.reservations.support.TestFixtures;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("ItineraryAssembler")
class ItineraryAssemblerTest {

    private final ItineraryAssembler assembler = new ItineraryAssembler();

    @Test
    @DisplayName("builds the domain itinerary keeping the order of the segments")
    void buildsItineraryPreservingOrder() {
        Itinerary itinerary = assembler.toItinerary(TestFixtures.connectingItineraryData());

        assertThat(itinerary.id()).isEmpty();
        assertThat(itinerary.segments()).hasSize(2);
        assertThat(itinerary.origin()).isEqualTo(TestFixtures.EZE);
        assertThat(itinerary.destination()).isEqualTo(TestFixtures.MAD);
        assertThat(itinerary.segments().getFirst().destination()).isEqualTo(TestFixtures.SCL);
        assertThat(itinerary.price().amount()).isEqualByComparingTo("1980.00");
    }

    @Test
    @DisplayName("the segments it builds have no id: persistence resolves them")
    void buildsSegmentsWithoutId() {
        assertThat(assembler.toItinerary(TestFixtures.itineraryData()).segments())
                .allSatisfy(segment -> assertThat(segment.id()).isEmpty());
    }

    @Test
    @DisplayName("builds the passengers, with and without a document")
    void buildsPassengers() {
        List<Passenger> passengers = assembler.toPassengers(List.of(
                new PassengerData("Ana", "Pérez", LocalDate.of(1990, 5, 20), "30123456"),
                new PassengerData("Juan", "Gómez", LocalDate.of(1985, 1, 2), null)));

        assertThat(passengers).hasSize(2);
        assertThat(passengers.getFirst().documentNumber()).contains("30123456");
        assertThat(passengers.getLast().documentNumber()).isEmpty();
        assertThat(passengers)
                .allSatisfy(passenger -> assertThat(passenger.id()).isEmpty());
    }

    @Test
    @DisplayName("propagates the domain validations in the translation")
    void propagatesDomainValidations() {
        ItineraryData invalidCode = new ItineraryData(
                BigDecimal.TEN,
                "USD",
                List.of(TestFixtures.segmentData(TestFixtures.EZE, TestFixtures.SCL, TestFixtures.DEPARTURE)));
        assertThat(assembler.toItinerary(invalidCode)).isNotNull();

        ItineraryData noSegments = new ItineraryData(BigDecimal.TEN, "USD", List.of());
        assertThatThrownBy(() -> assembler.toItinerary(noSegments)).isInstanceOf(InvalidItineraryException.class);

        ItineraryData invalidCurrency = new ItineraryData(
                BigDecimal.TEN,
                "DOLLARS",
                List.of(TestFixtures.segmentData(TestFixtures.EZE, TestFixtures.SCL, TestFixtures.DEPARTURE)));
        assertThatThrownBy(() -> assembler.toItinerary(invalidCurrency)).isInstanceOf(InvalidMoneyException.class);

        ItineraryData invalidAirport = new ItineraryData(
                BigDecimal.TEN,
                "USD",
                List.of(new com.twa.reservations.application.port.in.SegmentData(
                        "EZEE", "SCL", TestFixtures.AIRLINE, TestFixtures.DEPARTURE)));
        assertThatThrownBy(() -> assembler.toItinerary(invalidAirport)).isInstanceOf(InvalidAirportCodeException.class);

        assertThatThrownBy(() ->
                        assembler.toPassengers(List.of(new PassengerData("", "Pérez", LocalDate.of(1990, 5, 20), "1"))))
                .isInstanceOf(InvalidPassengerException.class);
    }

    @Test
    @DisplayName("rejects null inputs")
    void rejectsNulls() {
        assertThatNullPointerException().isThrownBy(() -> assembler.toItinerary(null));
        assertThatNullPointerException().isThrownBy(() -> assembler.toPassengers(null));
    }
}
