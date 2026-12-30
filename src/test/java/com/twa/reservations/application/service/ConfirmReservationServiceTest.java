package com.twa.reservations.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.twa.reservations.application.exception.ConcurrentUpdateException;
import com.twa.reservations.application.exception.ReservationNotFoundException;
import com.twa.reservations.application.port.in.ConfirmReservationCommand;
import com.twa.reservations.application.port.out.AuditTrailPort;
import com.twa.reservations.application.port.out.EventOutboxPort;
import com.twa.reservations.application.port.out.ReservationRepositoryPort;
import com.twa.reservations.domain.event.DomainEvent;
import com.twa.reservations.domain.event.ReservationConfirmed;
import com.twa.reservations.domain.exception.ReservationNotModifiableException;
import com.twa.reservations.domain.model.Reservation;
import com.twa.reservations.domain.model.ReservationStatus;
import com.twa.reservations.support.TestFixtures;
import java.util.Collection;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("ConfirmReservationService")
class ConfirmReservationServiceTest {

    @Mock
    private ReservationRepositoryPort reservationRepository;

    @Mock
    private EventOutboxPort eventOutbox;

    @Mock
    private AuditTrailPort auditTrail;

    private ConfirmReservationService service;

    @BeforeEach
    void setUp() {
        service = new ConfirmReservationService(
                reservationRepository, eventOutbox, auditTrail, TestFixtures.fixedClock());
        lenient()
                .when(reservationRepository.save(any(Reservation.class)))
                .thenAnswer(invocation -> invocation.<Reservation>getArgument(0).withVersion(1L));
    }

    private ConfirmReservationCommand command(long expectedVersion) {
        return new ConfirmReservationCommand(
                TestFixtures.RESERVATION_ID.value(), expectedVersion, TestFixtures.owner());
    }

    @Test
    @DisplayName("confirms a pending reservation and enqueues the event")
    void confirmsPendingReservation() {
        when(reservationRepository.findById(TestFixtures.RESERVATION_ID))
                .thenReturn(Optional.of(TestFixtures.storedReservation(0L)));

        Reservation confirmed = service.confirm(command(0L));

        ArgumentCaptor<Reservation> saved = ArgumentCaptor.forClass(Reservation.class);
        verify(reservationRepository).save(saved.capture());
        assertThat(saved.getValue().status()).isEqualTo(ReservationStatus.CONFIRMED);
        assertThat(confirmed.version()).isEqualTo(1L);

        ArgumentCaptor<Collection<DomainEvent>> events = ArgumentCaptor.captor();
        verify(eventOutbox).enqueue(events.capture());
        assertThat(events.getValue())
                .singleElement()
                .isInstanceOfSatisfying(
                        ReservationConfirmed.class,
                        event -> assertThat(event.eventType()).isEqualTo(ReservationConfirmed.TYPE));
    }

    @Test
    @DisplayName("fails if the reservation does not exist")
    void failsWhenNotFound() {
        when(reservationRepository.findById(TestFixtures.RESERVATION_ID)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.confirm(command(0L))).isInstanceOf(ReservationNotFoundException.class);

        verify(reservationRepository, never()).save(any());
    }

    @Test
    @DisplayName("fails if another process modified the reservation")
    void failsOnVersionConflict() {
        when(reservationRepository.findById(TestFixtures.RESERVATION_ID))
                .thenReturn(Optional.of(TestFixtures.storedReservation(3L)));

        assertThatThrownBy(() -> service.confirm(command(2L))).isInstanceOf(ConcurrentUpdateException.class);

        verify(reservationRepository, never()).save(any());
        verify(eventOutbox, never()).enqueue(anyCollection());
    }

    @Test
    @DisplayName("does not confirm twice")
    void rejectsAlreadyConfirmedReservation() {
        when(reservationRepository.findById(TestFixtures.RESERVATION_ID))
                .thenReturn(Optional.of(TestFixtures.storedReservation(0L, ReservationStatus.CONFIRMED)));

        assertThatThrownBy(() -> service.confirm(command(0L))).isInstanceOf(ReservationNotModifiableException.class);

        verify(reservationRepository, never()).save(any());
        verify(eventOutbox, never()).enqueue(anyCollection());
    }

    @Test
    @DisplayName("rejects a null command")
    void rejectsNullCommand() {
        assertThatThrownBy(() -> service.confirm(null)).isInstanceOf(NullPointerException.class);
    }
}
