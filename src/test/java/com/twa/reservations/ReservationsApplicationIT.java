package com.twa.reservations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.twa.reservations.application.outbox.OutboxDispatchResult;
import com.twa.reservations.application.port.in.CancelReservationCommand;
import com.twa.reservations.application.port.in.CancelReservationUseCase;
import com.twa.reservations.application.port.in.ConfirmReservationCommand;
import com.twa.reservations.application.port.in.ConfirmReservationUseCase;
import com.twa.reservations.application.port.in.CreateReservationCommand;
import com.twa.reservations.application.port.in.CreateReservationResult;
import com.twa.reservations.application.port.in.CreateReservationUseCase;
import com.twa.reservations.application.port.in.DispatchPendingNotificationsUseCase;
import com.twa.reservations.application.port.in.GetReservationQuery;
import com.twa.reservations.application.port.in.GetReservationUseCase;
import com.twa.reservations.application.port.in.ModifyReservationCommand;
import com.twa.reservations.application.port.in.ModifyReservationUseCase;
import com.twa.reservations.application.port.out.AirportCatalogPort;
import com.twa.reservations.application.port.out.ReservationRepositoryPort;
import com.twa.reservations.domain.model.Reservation;
import com.twa.reservations.domain.model.ReservationStatus;
import com.twa.reservations.infrastructure.adapter.in.scheduling.OutboxDispatchScheduler;
import com.twa.reservations.support.AbstractPostgresIT;
import com.twa.reservations.support.TestFixtures;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;

/**
 * Verifies that the application starts and that the full flow works with the
 * real adapters: PostgreSQL with the schema created by Flyway.
 *
 * <p>It is the test that answers "does it work?": the unit tests check each
 * piece in isolation, and this one checks that the context is built (including
 * the validation that the JPA mapping matches the migration tables) and that
 * creating, reading, confirming, updating and cancelling a reservation fits
 * together end to end.
 */
@DisplayName("Reservations application (PostgreSQL)")
class ReservationsApplicationIT extends AbstractPostgresIT {

    @Autowired
    private ApplicationContext context;

    @Autowired
    private CreateReservationUseCase createReservation;

    @Autowired
    private GetReservationUseCase getReservation;

    @Autowired
    private ConfirmReservationUseCase confirmReservation;

    @Autowired
    private ModifyReservationUseCase modifyReservation;

    @Autowired
    private CancelReservationUseCase cancelReservation;

    @Autowired
    private DispatchPendingNotificationsUseCase dispatchNotifications;

    @Autowired
    private Clock clock;

    private CreateReservationCommand createCommand(Instant departure) {
        return new CreateReservationCommand(
                TestFixtures.owner(),
                UUID.randomUUID().toString(),
                new com.twa.reservations.application.port.in.ItineraryData(
                        new java.math.BigDecimal("1250.50"),
                        "USD",
                        List.of(TestFixtures.segmentData(TestFixtures.EZE, TestFixtures.SCL, departure))),
                TestFixtures.passengerData());
    }

    @Test
    @DisplayName("the context starts with a single adapter per port and the mapping validates against the schema")
    void contextLoads() {
        assertThat(context.getBeanNamesForType(CreateReservationUseCase.class)).hasSize(1);
        assertThat(context.getBeanNamesForType(ReservationRepositoryPort.class)).hasSize(1);
        assertThat(context.getBeanNamesForType(AirportCatalogPort.class)).hasSize(1);
        // Turned off by the integration test property.
        assertThat(context.getBeanNamesForType(OutboxDispatchScheduler.class)).isEmpty();
    }

    @Test
    @DisplayName("Flyway created the data model schema")
    void flywayCreatedTheSchema() {
        assertThat(jdbcTemplate.queryForList("""
                SELECT table_name FROM information_schema.tables
                WHERE table_schema = 'public' AND table_type = 'BASE TABLE'
                """, String.class))
                .contains(
                        "app_user",
                        "passenger",
                        "segment",
                        "itinerary",
                        "itinerary_segment",
                        "reservation",
                        "reservation_passenger",
                        "flyway_schema_history");
    }

    @Test
    @DisplayName("creates, reads, confirms, updates and cancels a reservation end to end")
    void runsTheFullReservationFlow() {
        Instant departure = clock.instant().plus(Duration.ofDays(30));

        Reservation created = createReservation.create(createCommand(departure)).reservation();
        assertThat(created.status()).isEqualTo(ReservationStatus.PENDING);
        assertThat(created.version()).isZero();
        assertThat(created.id()).isPresent();

        Reservation found = getReservation.get(new GetReservationQuery(created.requireId(), TestFixtures.owner()));
        assertThat(found.requireId()).isEqualTo(created.requireId());
        assertThat(found.itinerary().origin()).isEqualTo(TestFixtures.EZE);
        assertThat(found.passengers()).hasSize(1);

        Reservation confirmed = confirmReservation.confirm(
                new ConfirmReservationCommand(created.requireId().value(), found.version(), TestFixtures.owner()));
        assertThat(confirmed.status()).isEqualTo(ReservationStatus.CONFIRMED);
        assertThat(confirmed.version()).isEqualTo(1L);

        Instant newDeparture = departure.plus(Duration.ofDays(2));
        Reservation modified = modifyReservation.modify(new ModifyReservationCommand(
                created.requireId().value(),
                confirmed.version(),
                new com.twa.reservations.application.port.in.ItineraryData(
                        new java.math.BigDecimal("1980.00"),
                        "USD",
                        List.of(
                                TestFixtures.segmentData(TestFixtures.EZE, TestFixtures.SCL, newDeparture),
                                TestFixtures.segmentData(
                                        TestFixtures.SCL, TestFixtures.MAD, newDeparture.plus(Duration.ofHours(6))))),
                TestFixtures.owner()));
        assertThat(modified.itinerary().destination()).isEqualTo(TestFixtures.MAD);
        assertThat(modified.itinerary().segments()).hasSize(2);
        assertThat(modified.version()).isEqualTo(2L);

        Reservation cancelled = cancelReservation.cancel(
                new CancelReservationCommand(created.requireId().value(), modified.version(), TestFixtures.owner()));
        assertThat(cancelled.status()).isEqualTo(ReservationStatus.CANCELLED);
        assertThat(cancelled.version()).isEqualTo(3L);

        assertThat(getReservation
                        .get(new GetReservationQuery(created.requireId(), TestFixtures.owner()))
                        .status())
                .isEqualTo(ReservationStatus.CANCELLED);
        assertThat(countRows("reservation")).isEqualTo(1L);
    }

    @Test
    @DisplayName("a retry with the same idempotency key returns the same reservation")
    void isIdempotentOnRetry() {
        CreateReservationCommand command = createCommand(clock.instant().plus(Duration.ofDays(40)));

        CreateReservationResult first = createReservation.create(command);
        CreateReservationResult retry = createReservation.create(command);

        assertThat(first.created()).isTrue();
        // The retry creates nothing: it is what the adapter translates into 200 instead of 201.
        assertThat(retry.created()).isFalse();
        assertThat(retry.reservation().requireId())
                .isEqualTo(first.reservation().requireId());
        assertThat(countRows("reservation")).isEqualTo(1L);
        // A single notification: the creation one, not one per attempt.
        assertThat(outboxTypes("PENDING")).containsExactly("reservation.created");
    }

    @Test
    @DisplayName("two reservations with the same key cannot coexist")
    void rejectsDuplicateIdempotencyKeyFromAnotherPayload() {
        Instant departure = clock.instant().plus(Duration.ofDays(50));
        CreateReservationCommand command = createCommand(departure);
        createReservation.create(command);

        // Same key, different content: it is still the same attempt for the client,
        // so the already created reservation is returned instead of a new one.
        CreateReservationCommand sameKeyOtherFlight = new CreateReservationCommand(
                TestFixtures.owner(),
                command.idempotencyKey(),
                new com.twa.reservations.application.port.in.ItineraryData(
                        new java.math.BigDecimal("999.00"),
                        "USD",
                        List.of(TestFixtures.segmentData(TestFixtures.EZE, TestFixtures.GRU, departure))),
                TestFixtures.passengerData());

        assertThat(createReservation
                        .create(sameKeyOtherFlight)
                        .reservation()
                        .itinerary()
                        .destination())
                .isEqualTo(TestFixtures.SCL);
        assertThat(countRows("reservation")).isEqualTo(1L);
    }

    @Test
    @DisplayName("registers the user on their first reservation")
    void registersTheUserOnTheirFirstReservation() {
        assertThat(countRows("app_user")).isZero();

        Reservation created = createReservation
                .create(createCommand(clock.instant().plus(Duration.ofDays(10))))
                .reservation();

        assertThat(countRows("app_user")).isEqualTo(1L);
        assertThat(jdbcTemplate.queryForObject(
                        "SELECT email FROM app_user WHERE id = ?",
                        String.class,
                        created.userId().value()))
                .isEqualTo(TestFixtures.USER_EMAIL);
    }

    @Test
    @DisplayName("the second reservation with the same email reuses the user instead of duplicating it")
    void reusesTheUserAcrossReservations() {
        Reservation first = createReservation
                .create(createCommand(clock.instant().plus(Duration.ofDays(10))))
                .reservation();
        Reservation second = createReservation
                .create(createCommand(clock.instant().plus(Duration.ofDays(20))))
                .reservation();

        assertThat(second.userId()).isEqualTo(first.userId());
        assertThat(countRows("app_user")).isEqualTo(1L);
        assertThat(countRows("reservation")).isEqualTo(2L);
    }

    @Test
    @DisplayName("booking does not overwrite the profile of an existing user")
    void doesNotOverwriteAnExistingProfile() {
        long existingUserId = insertUser(TestFixtures.USER_EMAIL);

        Reservation created = createReservation
                .create(createCommand(clock.instant().plus(Duration.ofDays(10))))
                .reservation();

        assertThat(created.userId().value()).isEqualTo(existingUserId);
        assertThat(countRows("app_user")).isEqualTo(1L);
    }

    @Test
    @DisplayName("the operations leave their notification in the outbox and the dispatcher sends them")
    void notifiesEveryRelevantOperation() {
        Instant departure = clock.instant().plus(Duration.ofDays(45));

        Reservation created = createReservation.create(createCommand(departure)).reservation();
        Reservation confirmed = confirmReservation.confirm(
                new ConfirmReservationCommand(created.requireId().value(), created.version(), TestFixtures.owner()));
        cancelReservation.cancel(
                new CancelReservationCommand(created.requireId().value(), confirmed.version(), TestFixtures.owner()));

        // The three events are in the TABLE, not in the heap: they survive a
        // process restart and are the same for all the instances.
        assertThat(outboxTypes("PENDING"))
                .containsExactly("reservation.created", "reservation.confirmed", "reservation.cancelled");

        OutboxDispatchResult result = dispatchNotifications.dispatchPending(50);

        assertThat(result.dispatched()).isGreaterThanOrEqualTo(3);
        assertThat(result.failed()).isZero();
        assertThat(countOutbox("PENDING")).isZero();
        assertThat(countOutbox("DISPATCHED")).isEqualTo(3L);
    }

    @Test
    @DisplayName("if the reservation does not exist, the query fails with the business error")
    void failsForUnknownReservation() {
        assertThatThrownBy(() -> getReservation.get(new GetReservationQuery(
                        com.twa.reservations.domain.model.ReservationId.of(999_999L), TestFixtures.owner())))
                .isInstanceOf(com.twa.reservations.application.exception.ReservationNotFoundException.class);
    }

    @Test
    @DisplayName("an update with an old version is rejected with a business 409")
    void rejectsStaleVersion() {
        Reservation created = createReservation
                .create(createCommand(clock.instant().plus(Duration.ofDays(60))))
                .reservation();
        confirmReservation.confirm(
                new ConfirmReservationCommand(created.requireId().value(), 0L, TestFixtures.owner()));

        assertThatThrownBy(() -> cancelReservation.cancel(
                        new CancelReservationCommand(created.requireId().value(), 0L, TestFixtures.owner())))
                .isInstanceOf(com.twa.reservations.application.exception.ConcurrentUpdateException.class);
    }
}
