package com.twa.reservations.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.twa.reservations.application.exception.DuplicateReservationException;
import com.twa.reservations.application.exception.UnknownAirportException;
import com.twa.reservations.application.port.in.CreateReservationCommand;
import com.twa.reservations.application.port.in.CreateReservationResult;
import com.twa.reservations.application.port.in.ItineraryData;
import com.twa.reservations.application.port.in.PassengerData;
import com.twa.reservations.application.port.out.AirportCatalogPort;
import com.twa.reservations.application.port.out.AuditTrailPort;
import com.twa.reservations.application.port.out.EventOutboxPort;
import com.twa.reservations.application.port.out.ReservationRepositoryPort;
import com.twa.reservations.application.port.out.UserRepositoryPort;
import com.twa.reservations.domain.access.Actor;
import com.twa.reservations.domain.event.DomainEvent;
import com.twa.reservations.domain.event.ReservationCreated;
import com.twa.reservations.domain.exception.InvalidReservationException;
import com.twa.reservations.domain.exception.ItineraryAlreadyDepartedException;
import com.twa.reservations.domain.model.AirportCode;
import com.twa.reservations.domain.model.Email;
import com.twa.reservations.domain.model.Reservation;
import com.twa.reservations.domain.model.ReservationId;
import com.twa.reservations.domain.model.ReservationStatus;
import com.twa.reservations.domain.model.User;
import com.twa.reservations.domain.model.UserId;
import com.twa.reservations.support.TestFixtures;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("CreateReservationService")
class CreateReservationServiceTest {

    @Mock
    private ReservationRepositoryPort reservationRepository;

    @Mock
    private AirportCatalogPort airportCatalog;

    @Mock
    private EventOutboxPort eventOutbox;

    @Mock
    private UserRepositoryPort userRepository;

    @Mock
    private AuditTrailPort auditTrail;

    private CreateReservationService service;

    @BeforeEach
    void setUp() {
        // Two pieces: the use case, which validates against the catalog OUTSIDE
        // the transaction, and the transactional collaborator, which only
        // touches the database. Both are real because what is tested is the
        // whole flow; the split exists so that a slow network call does not
        // hold a pool connection, not to be able to mock one half.
        ItineraryAssembler assembler = new ItineraryAssembler();
        service = new CreateReservationService(
                assembler,
                new AirportExistenceValidator(airportCatalog),
                new ReservationIdempotencyLookup(userRepository, reservationRepository),
                new CreateReservationTransaction(
                        reservationRepository, userRepository, assembler, eventOutbox, auditTrail),
                TestFixtures.fixedClock());

        // Happy path by default; each test overrides it if it needs another one.
        // It is declared lenient because several tests fail before using it,
        // which is exactly what they verify.
        lenient().when(airportCatalog.unknown(anyCollection())).thenReturn(Set.of());
        lenient().when(userRepository.findByEmail(any())).thenReturn(Optional.of(TestFixtures.storedUser()));
        lenient()
                .when(reservationRepository.findByIdempotencyKey(TestFixtures.USER_ID, TestFixtures.IDEMPOTENCY_KEY))
                .thenReturn(Optional.empty());
        lenient().when(userRepository.findOrRegister(any(User.class))).thenReturn(TestFixtures.storedUser());
        lenient()
                .when(reservationRepository.save(any(Reservation.class)))
                .thenAnswer(invocation -> invocation.<Reservation>getArgument(0).withId(TestFixtures.RESERVATION_ID));
    }

    @Test
    @DisplayName("creates the pending reservation from the command")
    void createsPendingReservation() {
        CreateReservationResult result = service.create(TestFixtures.createCommand());
        Reservation created = result.reservation();

        assertThat(result.created()).isTrue();
        assertThat(created.status()).isEqualTo(ReservationStatus.PENDING);
        assertThat(created.requireId()).isEqualTo(TestFixtures.RESERVATION_ID);
        assertThat(created.userId()).isEqualTo(TestFixtures.USER_ID);
        assertThat(created.idempotencyKey()).isEqualTo(TestFixtures.IDEMPOTENCY_KEY);
        assertThat(created.itinerary().origin()).isEqualTo(TestFixtures.EZE);
        assertThat(created.itinerary().destination()).isEqualTo(TestFixtures.SCL);
        assertThat(created.passengers()).hasSize(1);
        // The instant comes from the injected Clock, not from Instant.now().
        assertThat(created.createdAt()).isEqualTo(TestFixtures.NOW);
    }

    @Test
    @DisplayName("persists the reservation without an id and enqueues the event with the id already assigned")
    void persistsAndEnqueuesEvent() {
        service.create(TestFixtures.createCommand());

        ArgumentCaptor<Reservation> saved = ArgumentCaptor.forClass(Reservation.class);
        verify(reservationRepository).save(saved.capture());
        assertThat(saved.getValue().id()).isEmpty();
        assertThat(saved.getValue().version()).isZero();

        ArgumentCaptor<Collection<DomainEvent>> events = ArgumentCaptor.captor();
        verify(eventOutbox).enqueue(events.capture());
        assertThat(events.getValue()).singleElement().isInstanceOfSatisfying(ReservationCreated.class, event -> {
            assertThat(event.eventType()).isEqualTo(ReservationCreated.TYPE);
            assertThat(event.reservationId()).isEqualTo(TestFixtures.RESERVATION_ID);
            assertThat(event.userId()).isEqualTo(TestFixtures.USER_ID);
            assertThat(event.passengerCount()).isEqualTo(1);
            assertThat(event.itinerary().origin()).isEqualTo(TestFixtures.EZE);
            assertThat(event.occurredAt()).isEqualTo(TestFixtures.NOW);
        });
    }

    @Test
    @DisplayName("on a retry with the same key returns the existing reservation and does not notify again")
    void isIdempotentOnRetry() {
        Reservation existing = TestFixtures.storedReservation(2L);
        when(reservationRepository.findByIdempotencyKey(TestFixtures.USER_ID, TestFixtures.IDEMPOTENCY_KEY))
                .thenReturn(Optional.of(existing));

        CreateReservationResult result = service.create(TestFixtures.createCommand());

        assertThat(result.reservation()).isSameAs(existing);
        // What tells a retry from a creation: the adapter translates it to 200 instead of 201.
        assertThat(result.created()).isFalse();
        verify(reservationRepository, never()).save(any());
        // The retry looks up the user (it needs its id to scope the key) but
        // does not register anyone.
        verify(userRepository, never()).findOrRegister(any());
        verify(eventOutbox, never()).enqueue(anyCollection());
    }

    @Test
    @DisplayName("if it loses the race for the idempotency key, propagates the duplicate without notifying")
    void propagatesDuplicateWhenLosingTheRace() {
        when(reservationRepository.save(any(Reservation.class)))
                .thenThrow(new DuplicateReservationException(TestFixtures.IDEMPOTENCY_KEY, new RuntimeException()));

        assertThatThrownBy(() -> service.create(TestFixtures.createCommand()))
                .isInstanceOf(DuplicateReservationException.class);

        verify(eventOutbox, never()).enqueue(anyCollection());
    }

    @Test
    @DisplayName("validates every airport of the itinerary against the master data")
    void validatesEveryAirport() {
        CreateReservationCommand withConnection = new CreateReservationCommand(
                TestFixtures.owner(), TestFixtures.IDEMPOTENCY_KEY.value().toString(),
                TestFixtures.connectingItineraryData(), TestFixtures.passengerData());

        service.create(withConnection);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<java.util.Collection<AirportCode>> captor = ArgumentCaptor.forClass(java.util.Collection.class);
        verify(airportCatalog).unknown(captor.capture());
        assertThat(captor.getValue()).containsExactlyInAnyOrder(TestFixtures.EZE, TestFixtures.SCL, TestFixtures.MAD);
    }

    @Test
    @DisplayName("if an airport does not exist, neither persists nor notifies")
    void rejectsUnknownAirport() {
        when(airportCatalog.unknown(anyCollection())).thenReturn(Set.of(TestFixtures.SCL));

        assertThatThrownBy(() -> service.create(TestFixtures.createCommand()))
                .isInstanceOf(UnknownAirportException.class)
                .hasMessageContaining("SCL");

        verify(reservationRepository, never()).save(any());
        verifyNoInteractions(eventOutbox);
    }

    @Test
    @DisplayName("rejects an itinerary that already departed, without writing")
    void rejectsDepartedItinerary() {
        ItineraryData past = new ItineraryData(
                new BigDecimal("100.00"),
                "USD",
                List.of(TestFixtures.segmentData(
                        TestFixtures.EZE, TestFixtures.SCL, TestFixtures.NOW.minus(Duration.ofDays(1)))));
        CreateReservationCommand command = new CreateReservationCommand(
                TestFixtures.owner(),
                TestFixtures.IDEMPOTENCY_KEY.value().toString(),
                past,
                TestFixtures.passengerData());

        assertThatThrownBy(() -> service.create(command)).isInstanceOf(ItineraryAlreadyDepartedException.class);

        verify(reservationRepository, never()).save(any());
        verify(eventOutbox, never()).enqueue(anyCollection());
    }

    @Test
    @DisplayName("rejects a reservation without passengers")
    void rejectsReservationWithoutPassengers() {
        CreateReservationCommand command = new CreateReservationCommand(
                TestFixtures.owner(), TestFixtures.IDEMPOTENCY_KEY.value().toString(),
                TestFixtures.itineraryData(), List.of());

        assertThatThrownBy(() -> service.create(command))
                .isInstanceOf(InvalidReservationException.class)
                .hasMessageContaining("at least one passenger");

        verify(reservationRepository, never()).save(any());
    }

    @Test
    @DisplayName("rejects the same passenger twice in the reservation")
    void rejectsDuplicatePassengers() {
        CreateReservationCommand command = new CreateReservationCommand(
                TestFixtures.owner(),
                TestFixtures.IDEMPOTENCY_KEY.value().toString(),
                TestFixtures.itineraryData(),
                List.of(
                        new PassengerData("Ana", "Pérez", LocalDate.of(1990, 5, 20), "30123456"),
                        new PassengerData("Ana", "Pérez", LocalDate.of(1990, 5, 20), "30123456")));

        assertThatThrownBy(() -> service.create(command))
                .isInstanceOf(InvalidReservationException.class)
                .hasMessageContaining("more than once");
    }

    @Test
    @DisplayName("rejects an idempotency key that is not a UUID")
    void rejectsMalformedIdempotencyKey() {
        CreateReservationCommand command = new CreateReservationCommand(
                TestFixtures.owner(), "not-a-uuid", TestFixtures.itineraryData(), TestFixtures.passengerData());

        assertThatThrownBy(() -> service.create(command))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("is not a valid UUID");

        verifyNoInteractions(reservationRepository, eventOutbox);
    }

    @Test
    @DisplayName("rejects a null command")
    void rejectsNullCommand() {
        assertThatThrownBy(() -> service.create(null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    @DisplayName("requires all its dependencies")
    void requiresDependencies() {
        ItineraryAssembler assembler = new ItineraryAssembler();
        AirportExistenceValidator validator = new AirportExistenceValidator(airportCatalog);
        CreateReservationTransaction transaction = new CreateReservationTransaction(
                reservationRepository, userRepository, assembler, eventOutbox, auditTrail);

        ReservationIdempotencyLookup lookup = new ReservationIdempotencyLookup(userRepository, reservationRepository);

        assertThatThrownBy(() ->
                        new CreateReservationService(null, validator, lookup, transaction, TestFixtures.fixedClock()))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() ->
                        new CreateReservationService(assembler, null, lookup, transaction, TestFixtures.fixedClock()))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new CreateReservationService(
                        assembler, validator, null, transaction, TestFixtures.fixedClock()))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() ->
                        new CreateReservationService(assembler, validator, lookup, null, TestFixtures.fixedClock()))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new CreateReservationService(assembler, validator, lookup, transaction, null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() ->
                        new CreateReservationTransaction(null, userRepository, assembler, eventOutbox, auditTrail))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new CreateReservationTransaction(
                        reservationRepository, null, assembler, eventOutbox, auditTrail))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new CreateReservationTransaction(
                        reservationRepository, userRepository, assembler, null, auditTrail))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    @DisplayName("resolves the user by email and assigns the reservation to it")
    void resolvesTheUserByEmail() {
        service.create(TestFixtures.createCommand());

        ArgumentCaptor<User> candidate = ArgumentCaptor.captor();
        verify(userRepository).findOrRegister(candidate.capture());

        // It goes without an id: who it is is decided by the email, not by a
        // number the client has no way of knowing.
        assertThat(candidate.getValue().id()).isEmpty();
        assertThat(candidate.getValue().email().value()).isEqualTo(TestFixtures.USER_EMAIL);
        assertThat(candidate.getValue().registeredAt()).isEqualTo(TestFixtures.NOW);

        ArgumentCaptor<Reservation> saved = ArgumentCaptor.forClass(Reservation.class);
        verify(reservationRepository).save(saved.capture());
        assertThat(saved.getValue().userId()).isEqualTo(TestFixtures.USER_ID);
    }

    @Test
    @DisplayName("does not register the user if the request is going to be rejected anyway")
    void doesNotRegisterTheUserWhenTheRequestIsRejected() {
        when(airportCatalog.unknown(anyCollection())).thenReturn(Set.of(TestFixtures.SCL));

        assertThatThrownBy(() -> service.create(TestFixtures.createCommand()))
                .isInstanceOf(UnknownAirportException.class);

        // It is looked up (its id is needed to resolve the idempotency key)
        // but not registered: an invalid request cannot leave a row in the
        // user master data.
        verify(userRepository, never()).findOrRegister(any());
    }

    @Test
    @DisplayName("the reservation is in the name of the requester, nobody else")
    void theBuyerIsAlwaysTheCaller() {
        // Mitigation of T-07. There is no longer any data in the body that can
        // end up being the buyer's identity: the only possible source is the
        // Actor, and the Actor comes from the token.
        Actor stranger = TestFixtures.stranger();
        when(userRepository.findByEmail(Email.of(TestFixtures.OTHER_USER_EMAIL)))
                .thenReturn(Optional.empty());
        when(userRepository.findOrRegister(any(User.class)))
                .thenAnswer(invocation -> invocation.<User>getArgument(0).id().isPresent()
                        ? invocation.<User>getArgument(0)
                        : User.of(
                                UserId.of(77L),
                                stranger.email(),
                                stranger.firstName(),
                                stranger.lastName(),
                                TestFixtures.NOW));

        service.create(TestFixtures.createCommand(stranger));

        ArgumentCaptor<User> registered = ArgumentCaptor.captor();
        verify(userRepository).findOrRegister(registered.capture());
        assertThat(registered.getValue().email()).isEqualTo(Email.of(TestFixtures.OTHER_USER_EMAIL));
        assertThat(registered.getValue().firstName()).isEqualTo("Bruno");
    }

    @Test
    @DisplayName("the created reservation starts without a ReservationId until persistence assigns it")
    void idComesFromPersistence() {
        when(reservationRepository.save(any(Reservation.class)))
                .thenAnswer(invocation -> invocation.<Reservation>getArgument(0).withId(ReservationId.of(99L)));

        assertThat(service.create(TestFixtures.createCommand())
                        .reservation()
                        .requireId()
                        .value())
                .isEqualTo(99L);
    }
}
