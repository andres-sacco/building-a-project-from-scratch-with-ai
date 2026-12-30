package com.twa.reservations.infrastructure.adapter.in.rest.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import com.twa.reservations.application.port.in.CreateReservationCommand;
import com.twa.reservations.application.query.ReservationSearchCriteria;
import com.twa.reservations.application.query.ReservationSortBy;
import com.twa.reservations.application.query.ResultPage;
import com.twa.reservations.application.query.SortDirection;
import com.twa.reservations.domain.model.Reservation;
import com.twa.reservations.domain.model.ReservationStatus;
import com.twa.reservations.infrastructure.adapter.in.rest.dto.CreateReservationRequest;
import com.twa.reservations.infrastructure.adapter.in.rest.dto.ItineraryRequest;
import com.twa.reservations.infrastructure.adapter.in.rest.dto.ListReservationsParams;
import com.twa.reservations.infrastructure.adapter.in.rest.dto.PassengerRequest;
import com.twa.reservations.infrastructure.adapter.in.rest.dto.ReservationPageResponse;
import com.twa.reservations.infrastructure.adapter.in.rest.dto.ReservationResponse;
import com.twa.reservations.infrastructure.adapter.in.rest.dto.ReservationStatusDto;
import com.twa.reservations.infrastructure.adapter.in.rest.dto.SegmentRequest;
import com.twa.reservations.support.TestFixtures;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("ReservationRestMapper")
class ReservationRestMapperTest {

    private static final UUID KEY = UUID.fromString("3f1a9c7e-0f6e-4a39-9d2c-8b5f0c1e7a44");

    private final ReservationRestMapper mapper = new ReservationRestMapper();

    @Test
    @DisplayName("builds the command with the idempotency key from the header, not from the body")
    void buildsCreateCommand() {
        CreateReservationRequest request = new CreateReservationRequest(
                new ItineraryRequest(
                        "1250.50",
                        "USD",
                        List.of(new SegmentRequest("EZE", "SCL", "AEROLINEAS ARGENTINAS", TestFixtures.DEPARTURE))),
                List.of(new PassengerRequest("Ana", "Pérez", LocalDate.of(1990, 5, 20), "30123456")));

        CreateReservationCommand command = mapper.toCommand(request, KEY, TestFixtures.owner());

        // The buyer comes from the actor and not from the body: the request no
        // longer has a way to name anyone.
        assertThat(command.actor().email().value()).isEqualTo(TestFixtures.USER_EMAIL);
        assertThat(command.actor().firstName()).isEqualTo("Ana");
        assertThat(command.actor().lastName()).isEqualTo("Pérez");
        assertThat(command.idempotencyKey()).isEqualTo(KEY.toString());
        assertThat(command.itinerary().price()).isEqualByComparingTo(new BigDecimal("1250.50"));
        assertThat(command.itinerary().currency()).isEqualTo("USD");
        assertThat(command.itinerary().segments()).singleElement().satisfies(segment -> {
            assertThat(segment.originAirportCode()).isEqualTo("EZE");
            assertThat(segment.destinationAirportCode()).isEqualTo("SCL");
            assertThat(segment.departureAt()).isEqualTo(TestFixtures.DEPARTURE);
        });
        assertThat(command.passengers())
                .singleElement()
                .satisfies(passenger -> assertThat(passenger.documentNumber()).isEqualTo("30123456"));
    }

    @Test
    @DisplayName("the price travels as a string and is converted without losing decimals")
    void keepsDecimalPrecision() {
        CreateReservationRequest request = new CreateReservationRequest(
                new ItineraryRequest(
                        "0.10",
                        "usd".toUpperCase(java.util.Locale.ROOT),
                        List.of(new SegmentRequest("EZE", "SCL", "AR", TestFixtures.DEPARTURE))),
                List.of(new PassengerRequest("Ana", "Pérez", LocalDate.of(1990, 5, 20), null)));

        assertThat(mapper.toCommand(request, KEY, TestFixtures.owner())
                        .itinerary()
                        .price())
                .isEqualByComparingTo(new BigDecimal("0.10"))
                .hasToString("0.10");
    }

    @Test
    @DisplayName("the response exposes neither the version nor the idempotency key")
    void responseHidesConcurrencyAndIdempotencyDetails() {
        ReservationResponse response = mapper.toResponse(TestFixtures.storedReservation(7L));

        assertThat(response.id()).isEqualTo("10");
        // The API identifies the user by email: the database id is not exposed.
        assertThat(response.userId()).isEqualTo(TestFixtures.USER_EMAIL);
        assertThat(response.status()).isEqualTo(ReservationStatusDto.PENDING);
        assertThat(response.cancelledAt()).isNull();
        // No DTO field talks about version or key: if someone added them, this
        // assert on the shape of the record gives it away.
        assertThat(ReservationResponse.class.getRecordComponents())
                .extracting(java.lang.reflect.RecordComponent::getName)
                .containsExactly(
                        "id", "status", "userId", "itinerary", "passengers", "createdAt", "updatedAt", "cancelledAt");
    }

    @Test
    @DisplayName("numbers the segments by their position in the itinerary, starting at 1")
    void numbersSegments() {
        Reservation reservation = TestFixtures.storedReservation(0L);

        assertThat(mapper.toResponse(reservation).itinerary().segments())
                .extracting("position")
                .containsExactly(1);
    }

    @Test
    @DisplayName("a cancelled reservation reports the cancellation date as its last update")
    void derivesCancellationInstant() {
        Reservation cancelled = TestFixtures.storedReservation(2L, ReservationStatus.CANCELLED);

        assertThat(mapper.toResponse(cancelled).cancelledAt()).isEqualTo(cancelled.updatedAt());
    }

    @Test
    @DisplayName("the page carries the computed metadata, not only the items")
    void mapsPageMetadata() {
        ResultPage<Reservation> page = new ResultPage<>(List.of(TestFixtures.storedReservation(0L)), 2, 5, 37L);

        ReservationPageResponse response = mapper.toResponse(page);

        assertThat(response.items()).hasSize(1);
        assertThat(response.page().number()).isEqualTo(2);
        assertThat(response.page().size()).isEqualTo(5);
        assertThat(response.page().totalElements()).isEqualTo(37L);
        assertThat(response.page().totalPages()).isEqualTo(8);
    }

    @Test
    @DisplayName("translates the contract sort order into the application vocabulary")
    void translatesSort() {
        ReservationSearchCriteria byDeparture = mapper.toCriteria(
                new ListReservationsParams(null, null, null, null, null, null, "firstDepartureAt,asc"));

        assertThat(byDeparture.sortBy()).isEqualTo(ReservationSortBy.FIRST_DEPARTURE_AT);
        assertThat(byDeparture.direction()).isEqualTo(SortDirection.ASC);

        ReservationSearchCriteria byDefault = mapper.toCriteria(ListReservationsParams.defaults());

        assertThat(byDefault.sortBy()).isEqualTo(ReservationSortBy.CREATED_AT);
        assertThat(byDefault.direction()).isEqualTo(SortDirection.DESC);
        assertThat(byDefault.page()).isZero();
        assertThat(byDefault.size()).isEqualTo(20);
    }

    @Test
    @DisplayName("missing filters do not restrict the search")
    void emptyFiltersDoNotRestrict() {
        ReservationSearchCriteria criteria = mapper.toCriteria(ListReservationsParams.defaults());

        assertThat(criteria.userEmail()).isEmpty();
        assertThat(criteria.statuses()).isEmpty();
        assertThat(criteria.departureFrom()).isEmpty();
        assertThat(criteria.departureTo()).isEmpty();
        assertThat(criteria.filtersByStatus()).isFalse();
    }

    @Test
    @DisplayName("translates the contract statuses into the domain ones")
    void translatesStatuses() {
        ReservationSearchCriteria criteria = mapper.toCriteria(new ListReservationsParams(
                "ana.perez@example.com",
                List.of(ReservationStatusDto.PENDING, ReservationStatusDto.CANCELLED),
                null,
                null,
                1,
                50,
                null));

        assertThat(criteria.userEmail())
                .map(com.twa.reservations.domain.model.Email::value)
                .contains("ana.perez@example.com");
        assertThat(criteria.statuses())
                .containsExactlyInAnyOrder(ReservationStatus.PENDING, ReservationStatus.CANCELLED);
        assertThat(criteria.offset()).isEqualTo(50);
    }
}
