package com.twa.reservations.support;

import com.twa.reservations.application.port.in.CreateReservationCommand;
import com.twa.reservations.application.port.in.ItineraryData;
import com.twa.reservations.application.port.in.PassengerData;
import com.twa.reservations.application.port.in.SegmentData;
import com.twa.reservations.domain.access.Actor;
import com.twa.reservations.domain.model.AirportCode;
import com.twa.reservations.domain.model.Email;
import com.twa.reservations.domain.model.IdempotencyKey;
import com.twa.reservations.domain.model.Itinerary;
import com.twa.reservations.domain.model.ItineraryId;
import com.twa.reservations.domain.model.Money;
import com.twa.reservations.domain.model.Passenger;
import com.twa.reservations.domain.model.PassengerId;
import com.twa.reservations.domain.model.Reservation;
import com.twa.reservations.domain.model.ReservationId;
import com.twa.reservations.domain.model.ReservationStatus;
import com.twa.reservations.domain.model.Segment;
import com.twa.reservations.domain.model.SegmentId;
import com.twa.reservations.domain.model.User;
import com.twa.reservations.domain.model.UserId;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/**
 * Shared test data.
 *
 * <p>Centralizing it keeps each test from repeating the construction of the
 * aggregate and, above all, keeps a change in the model from forcing changes
 * in twenty files.
 */
public final class TestFixtures {

    /** Reference "now". All the tests work with a fixed time. */
    public static final Instant NOW = Instant.parse("2026-10-01T12:00:00Z");

    public static final Instant DEPARTURE = NOW.plus(Duration.ofDays(20));
    public static final Instant CONNECTION_DEPARTURE = DEPARTURE.plus(Duration.ofHours(6));

    public static final AirportCode EZE = AirportCode.of("EZE");
    public static final AirportCode SCL = AirportCode.of("SCL");
    public static final AirportCode MAD = AirportCode.of("MAD");
    public static final AirportCode GRU = AirportCode.of("GRU");

    public static final String AIRLINE = "AEROLINEAS ARGENTINAS";

    public static final UserId USER_ID = UserId.of(1L);
    public static final String USER_EMAIL = "ana.perez@example.com";

    /** Another owner, to test that they cannot reach the first one's reservations. */
    public static final String OTHER_USER_EMAIL = "bruno.diaz@example.com";

    public static final ReservationId RESERVATION_ID = ReservationId.of(10L);
    public static final IdempotencyKey IDEMPOTENCY_KEY =
            IdempotencyKey.of(UUID.fromString("11111111-1111-1111-1111-111111111111"));

    private TestFixtures() {}

    public static Clock fixedClock() {
        return Clock.fixed(NOW, ZoneOffset.UTC);
    }

    public static Money price() {
        return Money.of("1250.50", "USD");
    }

    public static Segment newSegment(AirportCode origin, AirportCode destination, Instant departureAt) {
        return Segment.newSegment(origin, destination, AIRLINE, departureAt);
    }

    public static Segment existingSegment(long id, AirportCode origin, AirportCode destination, Instant departureAt) {
        return Segment.existing(SegmentId.of(id), origin, destination, AIRLINE, departureAt);
    }

    /** Direct EZE-SCL flight, not departed yet. */
    public static Segment directSegment() {
        return newSegment(EZE, SCL, DEPARTURE);
    }

    /** Single-segment itinerary, not persisted. */
    public static Itinerary newItinerary() {
        return Itinerary.newItinerary(price(), List.of(directSegment()));
    }

    /** Itinerary with a connection: EZE-SCL and SCL-MAD, not persisted. */
    public static Itinerary connectingItinerary() {
        return Itinerary.newItinerary(
                price(), List.of(newSegment(EZE, SCL, DEPARTURE), newSegment(SCL, MAD, CONNECTION_DEPARTURE)));
    }

    /** Already persisted single-segment itinerary. */
    public static Itinerary existingItinerary(long id) {
        return Itinerary.existing(ItineraryId.of(id), price(), List.of(existingSegment(100L, EZE, SCL, DEPARTURE)));
    }

    /** Itinerary whose first segment already departed relative to {@link #NOW}. */
    public static Itinerary departedItinerary() {
        return Itinerary.newItinerary(price(), List.of(newSegment(EZE, SCL, NOW.minus(Duration.ofDays(1)))));
    }

    public static Passenger newPassenger() {
        return Passenger.newPassenger("Ana", "Pérez", LocalDate.of(1990, 5, 20), "30123456");
    }

    public static Passenger newPassenger(String firstName, String document) {
        return Passenger.newPassenger(firstName, "Pérez", LocalDate.of(1990, 5, 20), document);
    }

    public static Passenger existingPassenger(long id) {
        return Passenger.existing(PassengerId.of(id), "Ana", "Pérez", LocalDate.of(1990, 5, 20), "30123456");
    }

    public static List<Passenger> newPassengers() {
        return List.of(newPassenger());
    }

    // ---------------------------------------------------------------------
    // Input data of the use cases
    // ---------------------------------------------------------------------

    public static SegmentData segmentData(AirportCode origin, AirportCode destination, Instant departureAt) {
        return new SegmentData(origin.value(), destination.value(), AIRLINE, departureAt);
    }

    /** Input itinerary, a single EZE-SCL segment. */
    public static ItineraryData itineraryData() {
        return new ItineraryData(new java.math.BigDecimal("1250.50"), "USD", List.of(segmentData(EZE, SCL, DEPARTURE)));
    }

    /** Input itinerary with a connection, EZE-SCL-MAD. */
    public static ItineraryData connectingItineraryData() {
        return new ItineraryData(
                new java.math.BigDecimal("1980.00"),
                "USD",
                List.of(segmentData(EZE, SCL, DEPARTURE), segmentData(SCL, MAD, CONNECTION_DEPARTURE)));
    }

    /** Input data of the user who books. */
    // ---------------------------------------------------------------------
    // Identities
    // ---------------------------------------------------------------------

    /** The owner of {@link #storedReservation(long)}. */
    public static Actor owner() {
        return Actor.customer(Email.of(USER_EMAIL), "Ana", "Pérez");
    }

    /** Another owner: everything they request on the reservation above has to fail. */
    public static Actor stranger() {
        return Actor.customer(Email.of(OTHER_USER_EMAIL), "Bruno", "Díaz");
    }

    /** Internal operations: reaches other people's reservations. */
    public static Actor backoffice() {
        return Actor.backoffice(Email.of("support@twa.example"), "Support", "Reservations");
    }

    /** Already persisted user, with the reference id. */
    public static User storedUser() {
        return User.of(USER_ID, Email.of(USER_EMAIL), "Ana", "Pérez", NOW);
    }

    public static List<PassengerData> passengerData() {
        return List.of(new PassengerData("Ana", "Pérez", LocalDate.of(1990, 5, 20), "30123456"));
    }

    public static CreateReservationCommand createCommand() {
        return createCommand(owner());
    }

    public static CreateReservationCommand createCommand(Actor actor) {
        return new CreateReservationCommand(
                actor, IDEMPOTENCY_KEY.value().toString(), itineraryData(), passengerData());
    }

    /** New reservation, without id or version, in PENDING status. */
    public static Reservation newReservation() {
        return Reservation.create(storedUser(), IDEMPOTENCY_KEY, newItinerary(), newPassengers(), NOW);
    }

    /** Already persisted reservation, with the given version. */
    public static Reservation storedReservation(long version) {
        return storedReservation(version, ReservationStatus.PENDING);
    }

    /** Already persisted reservation, with the given version and status. */
    public static Reservation storedReservation(long version, ReservationStatus status) {
        return Reservation.rehydrate(
                RESERVATION_ID,
                storedUser(),
                IDEMPOTENCY_KEY,
                existingItinerary(50L),
                List.of(existingPassenger(200L)),
                status,
                NOW,
                NOW,
                version);
    }
}
