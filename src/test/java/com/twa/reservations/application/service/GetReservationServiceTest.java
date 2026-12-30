package com.twa.reservations.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.twa.reservations.application.audit.AuditAction;
import com.twa.reservations.application.audit.AuditEntry;
import com.twa.reservations.application.audit.AuditOutcome;
import com.twa.reservations.application.exception.ReservationNotFoundException;
import com.twa.reservations.application.port.in.GetReservationQuery;
import com.twa.reservations.application.port.out.AuditTrailPort;
import com.twa.reservations.application.port.out.ReservationRepositoryPort;
import com.twa.reservations.domain.model.Reservation;
import com.twa.reservations.support.TestFixtures;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("GetReservationService")
class GetReservationServiceTest {

    @Mock
    private ReservationRepositoryPort reservationRepository;

    @Mock
    private AuditTrailPort auditTrail;

    private GetReservationService service;

    @BeforeEach
    void setUp() {
        service = new GetReservationService(reservationRepository, auditTrail, TestFixtures.fixedClock());
    }

    private Reservation get(com.twa.reservations.domain.access.Actor actor) {
        return service.get(new GetReservationQuery(TestFixtures.RESERVATION_ID, actor));
    }

    @Test
    @DisplayName("the owner sees their reservation")
    void returnsReservationToItsOwner() {
        Reservation stored = TestFixtures.storedReservation(3L);
        when(reservationRepository.findById(TestFixtures.RESERVATION_ID)).thenReturn(Optional.of(stored));

        assertThat(get(TestFixtures.owner())).isSameAs(stored);
        verifyNoInteractions(auditTrail);
    }

    @Test
    @DisplayName("fails with ReservationNotFoundException if it does not exist")
    void failsWhenNotFound() {
        when(reservationRepository.findById(TestFixtures.RESERVATION_ID)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> get(TestFixtures.owner()))
                .isInstanceOf(ReservationNotFoundException.class)
                .hasMessageContaining("10");
    }

    @Test
    @DisplayName("someone else's reservation fails exactly like a nonexistent one")
    void aForeignReservationIsIndistinguishableFromAMissingOne() {
        // The heart of the T-02 mitigation. If a different exception came out
        // here (and therefore a 403 instead of a 404), walking through the
        // identifiers would tell how many reservations there are and which ones
        // are taken, which is half of the enumeration we wanted to close.
        when(reservationRepository.findById(TestFixtures.RESERVATION_ID))
                .thenReturn(Optional.of(TestFixtures.storedReservation(3L)));

        assertThatThrownBy(() -> get(TestFixtures.stranger()))
                .isInstanceOf(ReservationNotFoundException.class)
                .hasMessageContaining("10");
    }

    @Test
    @DisplayName("the attempt on someone else's reservation is audited even though the response is a 404")
    void auditsTheDeniedAttempt() {
        when(reservationRepository.findById(TestFixtures.RESERVATION_ID))
                .thenReturn(Optional.of(TestFixtures.storedReservation(3L)));

        assertThatThrownBy(() -> get(TestFixtures.stranger())).isInstanceOf(ReservationNotFoundException.class);

        ArgumentCaptor<AuditEntry> entry = ArgumentCaptor.captor();
        verify(auditTrail).record(entry.capture());
        assertThat(entry.getValue().action()).isEqualTo(AuditAction.RESERVATION_ACCESS_DENIED);
        assertThat(entry.getValue().outcome()).isEqualTo(AuditOutcome.DENIED);
        assertThat(entry.getValue().actor().value()).isEqualTo(TestFixtures.OTHER_USER_EMAIL);
        assertThat(entry.getValue().reservationId()).isEqualTo("10");
        assertThat(entry.getValue().resourceVersion()).isEmpty();
    }

    @Test
    @DisplayName("a reservation that does not exist generates no audit: there is no improper access attempt to record")
    void doesNotAuditAPlainMiss() {
        when(reservationRepository.findById(TestFixtures.RESERVATION_ID)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> get(TestFixtures.owner())).isInstanceOf(ReservationNotFoundException.class);

        verify(auditTrail, never()).record(org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("backoffice does reach someone else's reservation")
    void backofficeReachesForeignReservations() {
        Reservation stored = TestFixtures.storedReservation(3L);
        when(reservationRepository.findById(TestFixtures.RESERVATION_ID)).thenReturn(Optional.of(stored));

        assertThat(get(TestFixtures.backoffice())).isSameAs(stored);
    }

    @Test
    @DisplayName("rejects a request without an id or without a requester")
    void rejectsIncompleteQuery() {
        assertThatThrownBy(() -> service.get(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new GetReservationQuery(null, TestFixtures.owner()))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new GetReservationQuery(TestFixtures.RESERVATION_ID, null))
                .isInstanceOf(NullPointerException.class);
    }
}
