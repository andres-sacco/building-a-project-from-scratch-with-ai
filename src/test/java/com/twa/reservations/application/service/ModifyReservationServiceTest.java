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

import com.twa.reservations.application.exception.ConcurrentUpdateException;
import com.twa.reservations.application.exception.ReservationNotFoundException;
import com.twa.reservations.application.exception.UnknownAirportException;
import com.twa.reservations.application.port.in.ModifyReservationCommand;
import com.twa.reservations.application.port.out.AirportCatalogPort;
import com.twa.reservations.application.port.out.AuditTrailPort;
import com.twa.reservations.application.port.out.EventOutboxPort;
import com.twa.reservations.application.port.out.ReservationRepositoryPort;
import com.twa.reservations.domain.event.DomainEvent;
import com.twa.reservations.domain.event.ReservationModified;
import com.twa.reservations.domain.exception.ReservationNotModifiableException;
import com.twa.reservations.domain.model.Reservation;
import com.twa.reservations.domain.model.ReservationStatus;
import com.twa.reservations.support.TestFixtures;
import java.util.Collection;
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
@DisplayName("ModifyReservationService")
class ModifyReservationServiceTest {

    @Mock
    private ReservationRepositoryPort reservationRepository;

    @Mock
    private AirportCatalogPort airportCatalog;

    @Mock
    private EventOutboxPort eventOutbox;

    @Mock
    private AuditTrailPort auditTrail;

    private ModifyReservationService service;

    @BeforeEach
    void setUp() {
        // Same as in the creation: the use case checks preconditions and calls
        // the catalog outside the transaction; the transactional collaborator
        // reads again, checks the version again (which is the check that
        // counts) and writes.
        service = new ModifyReservationService(
                reservationRepository,
                new ItineraryAssembler(),
                new AirportExistenceValidator(airportCatalog),
                new ModifyReservationTransaction(reservationRepository, eventOutbox, auditTrail),
                auditTrail,
                TestFixtures.fixedClock());
        lenient().when(airportCatalog.unknown(anyCollection())).thenReturn(Set.of());
        lenient()
                .when(reservationRepository.save(any(Reservation.class)))
                .thenAnswer(invocation -> invocation.<Reservation>getArgument(0).withVersion(3L));
    }

    private ModifyReservationCommand command(long expectedVersion) {
        return new ModifyReservationCommand(
                TestFixtures.RESERVATION_ID.value(),
                expectedVersion,
                TestFixtures.connectingItineraryData(),
                TestFixtures.owner());
    }

    @Test
    @DisplayName("changes the itinerary and returns the reservation with the persisted version")
    void modifiesItinerary() {
        when(reservationRepository.findById(TestFixtures.RESERVATION_ID))
                .thenReturn(Optional.of(TestFixtures.storedReservation(2L, ReservationStatus.CONFIRMED)));

        Reservation modified = service.modify(command(2L));

        ArgumentCaptor<Reservation> saved = ArgumentCaptor.forClass(Reservation.class);
        verify(reservationRepository).save(saved.capture());
        assertThat(saved.getValue().itinerary().destination()).isEqualTo(TestFixtures.MAD);
        assertThat(saved.getValue().itinerary().segments()).hasSize(2);
        assertThat(saved.getValue().updatedAt()).isEqualTo(TestFixtures.NOW);
        assertThat(saved.getValue().status()).isEqualTo(ReservationStatus.CONFIRMED);
        assertThat(modified.version()).isEqualTo(3L);
    }

    @Test
    @DisplayName("enqueues the event with the previous and the new itinerary")
    void enqueuesModifiedEventWithBothItineraries() {
        when(reservationRepository.findById(TestFixtures.RESERVATION_ID))
                .thenReturn(Optional.of(TestFixtures.storedReservation(0L)));

        service.modify(command(0L));

        ArgumentCaptor<Collection<DomainEvent>> events = ArgumentCaptor.captor();
        verify(eventOutbox).enqueue(events.capture());
        assertThat(events.getValue()).singleElement().isInstanceOfSatisfying(ReservationModified.class, event -> {
            assertThat(event.reservationId()).isEqualTo(TestFixtures.RESERVATION_ID);
            assertThat(event.previousItinerary().destination()).isEqualTo(TestFixtures.SCL);
            assertThat(event.itinerary().destination()).isEqualTo(TestFixtures.MAD);
            assertThat(event.itinerary().segmentCount()).isEqualTo(2);
        });
    }

    @Test
    @DisplayName("fails if the reservation does not exist")
    void failsWhenNotFound() {
        when(reservationRepository.findById(TestFixtures.RESERVATION_ID)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.modify(command(0L)))
                .isInstanceOf(ReservationNotFoundException.class)
                .hasMessageContaining("10");

        verify(reservationRepository, never()).save(any());
        verifyNoInteractions(eventOutbox);
    }

    @Test
    @DisplayName("detects the version conflict before validating airports or writing")
    void detectsVersionConflictEarly() {
        when(reservationRepository.findById(TestFixtures.RESERVATION_ID))
                .thenReturn(Optional.of(TestFixtures.storedReservation(5L)));

        assertThatThrownBy(() -> service.modify(command(4L)))
                .isInstanceOf(ConcurrentUpdateException.class)
                .hasMessageContaining("expected version 4, actual 5");

        verifyNoInteractions(airportCatalog);
        verify(reservationRepository, never()).save(any());
        verify(eventOutbox, never()).enqueue(anyCollection());
    }

    @Test
    @DisplayName("if an airport of the new itinerary does not exist, it does not write")
    void rejectsUnknownAirport() {
        when(reservationRepository.findById(TestFixtures.RESERVATION_ID))
                .thenReturn(Optional.of(TestFixtures.storedReservation(0L)));
        when(airportCatalog.unknown(anyCollection())).thenReturn(Set.of(TestFixtures.MAD));

        assertThatThrownBy(() -> service.modify(command(0L)))
                .isInstanceOf(UnknownAirportException.class)
                .hasMessageContaining("MAD");

        verify(reservationRepository, never()).save(any());
        verify(eventOutbox, never()).enqueue(anyCollection());
    }

    @Test
    @DisplayName("propagates the domain rule when the reservation is cancelled")
    void propagatesDomainRule() {
        when(reservationRepository.findById(TestFixtures.RESERVATION_ID))
                .thenReturn(Optional.of(TestFixtures.storedReservation(0L, ReservationStatus.CANCELLED)));

        assertThatThrownBy(() -> service.modify(command(0L))).isInstanceOf(ReservationNotModifiableException.class);

        verify(reservationRepository, never()).save(any());
    }

    @Test
    @DisplayName("rejects a null command")
    void rejectsNullCommand() {
        assertThatThrownBy(() -> service.modify(null)).isInstanceOf(NullPointerException.class);
    }
}
