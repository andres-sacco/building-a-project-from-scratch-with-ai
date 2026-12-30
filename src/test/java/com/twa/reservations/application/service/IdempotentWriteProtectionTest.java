package com.twa.reservations.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.twa.reservations.application.port.in.CreateReservationResult;
import com.twa.reservations.application.port.out.AirportCatalogPort;
import com.twa.reservations.application.port.out.AuditTrailPort;
import com.twa.reservations.application.port.out.EventOutboxPort;
import com.twa.reservations.application.port.out.ReservationRepositoryPort;
import com.twa.reservations.application.port.out.UserRepositoryPort;
import com.twa.reservations.support.TestFixtures;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * No write is repeated without a key that protects it, and the key also
 * protects the provider.
 *
 * <p>The {@code Idempotency-Key} already prevented the double reservation.
 * What it did not prevent was <strong>amplification</strong>: a client that
 * gives up after thirty seconds and retries fired another full round of
 * queries against an already degraded catalog, while the previous request was
 * still running. The key protected the database, not the third party, and with
 * a slow catalog that is exactly what turns its degradation into its outage.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("The idempotency key protects the write and also the load")
class IdempotentWriteProtectionTest {

    @Mock
    private ReservationRepositoryPort reservationRepository;

    @Mock
    private UserRepositoryPort userRepository;

    @Mock
    private AirportCatalogPort airportCatalog;

    @Mock
    private EventOutboxPort eventOutbox;

    @Mock
    private AuditTrailPort auditTrail;

    private CreateReservationService service;

    @BeforeEach
    void setUp() {
        ItineraryAssembler assembler = new ItineraryAssembler();
        service = new CreateReservationService(
                assembler,
                new AirportExistenceValidator(airportCatalog),
                new ReservationIdempotencyLookup(userRepository, reservationRepository),
                new CreateReservationTransaction(
                        reservationRepository, userRepository, assembler, eventOutbox, auditTrail),
                TestFixtures.fixedClock());
        lenient().when(airportCatalog.unknown(anyCollection())).thenReturn(Set.of());
    }

    @Test
    @DisplayName("a retry with the same key does NOT query the catalog again")
    void aRetryWithTheSameKeyDoesNotHitTheCatalogAgain() {
        when(userRepository.findByEmail(any())).thenReturn(Optional.of(TestFixtures.storedUser()));
        when(reservationRepository.findByIdempotencyKey(TestFixtures.USER_ID, TestFixtures.IDEMPOTENCY_KEY))
                .thenReturn(Optional.of(TestFixtures.storedReservation(1L)));

        CreateReservationResult result = service.create(TestFixtures.createCommand());

        assertThat(result.created()).isFalse();
        verifyNoInteractions(airportCatalog);
        verify(reservationRepository, never()).save(any());
        verifyNoInteractions(eventOutbox);
    }

    @Test
    @DisplayName("the key is resolved BEFORE validating: if it already exists, there is nothing to validate")
    void theKeyIsResolvedBeforeValidating() {
        when(userRepository.findByEmail(any())).thenReturn(Optional.of(TestFixtures.storedUser()));
        when(reservationRepository.findByIdempotencyKey(TestFixtures.USER_ID, TestFixtures.IDEMPOTENCY_KEY))
                .thenReturn(Optional.of(TestFixtures.storedReservation(1L)));

        service.create(TestFixtures.createCommand());

        // The order IS the mitigation: it turns the user's retry into one index
        // query instead of eleven HTTP calls.
        verify(reservationRepository).findByIdempotencyKey(TestFixtures.USER_ID, TestFixtures.IDEMPOTENCY_KEY);
        verifyNoInteractions(airportCatalog);
    }

    @Test
    @DisplayName("a new request does validate: the shortcut does not swallow the normal path")
    void aFreshRequestStillValidates() {
        when(userRepository.findByEmail(any())).thenReturn(Optional.of(TestFixtures.storedUser()));
        when(reservationRepository.findByIdempotencyKey(TestFixtures.USER_ID, TestFixtures.IDEMPOTENCY_KEY))
                .thenReturn(Optional.empty());
        when(userRepository.findOrRegister(any())).thenReturn(TestFixtures.storedUser());
        when(reservationRepository.save(any()))
                .thenAnswer(invocation -> invocation
                        .<com.twa.reservations.domain.model.Reservation>getArgument(0)
                        .withId(TestFixtures.RESERVATION_ID));

        assertThat(service.create(TestFixtures.createCommand()).created()).isTrue();

        verify(airportCatalog).unknown(anyCollection());
    }

    @Test
    @DisplayName("the transaction checks the key again: there is a race between the read and the write")
    void theTransactionChecksTheKeyAgain() {
        when(userRepository.findByEmail(any())).thenReturn(Optional.of(TestFixtures.storedUser()));
        when(reservationRepository.findByIdempotencyKey(TestFixtures.USER_ID, TestFixtures.IDEMPOTENCY_KEY))
                .thenReturn(Optional.empty(), Optional.of(TestFixtures.storedReservation(1L)));

        CreateReservationResult result = service.create(TestFixtures.createCommand());

        // The pre-check is an optimization, not the guarantee: the guarantee is
        // still the database's UNIQUE resolved inside the transaction. If there
        // were only the one outside, two simultaneous requests with the same
        // key would create two reservations.
        assertThat(result.created()).isFalse();
        verify(reservationRepository, never()).save(any());
    }
}
