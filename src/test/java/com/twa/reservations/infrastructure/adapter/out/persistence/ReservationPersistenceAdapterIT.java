package com.twa.reservations.infrastructure.adapter.out.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.twa.reservations.application.exception.ConcurrentUpdateException;
import com.twa.reservations.application.exception.DuplicateReservationException;
import com.twa.reservations.application.exception.UnknownUserException;
import com.twa.reservations.domain.model.Email;
import com.twa.reservations.domain.model.IdempotencyKey;
import com.twa.reservations.domain.model.Itinerary;
import com.twa.reservations.domain.model.Passenger;
import com.twa.reservations.domain.model.Reservation;
import com.twa.reservations.domain.model.ReservationId;
import com.twa.reservations.domain.model.ReservationStatus;
import com.twa.reservations.domain.model.User;
import com.twa.reservations.domain.model.UserId;
import com.twa.reservations.support.AbstractPostgresIT;
import com.twa.reservations.support.TestFixtures;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;

@DisplayName("ReservationPersistenceAdapter (PostgreSQL)")
class ReservationPersistenceAdapterIT extends AbstractPostgresIT {

    @Autowired
    private ReservationPersistenceAdapter adapter;

    private User user;

    @BeforeEach
    void createUser() {
        user = User.of(
                UserId.of(insertUser(TestFixtures.USER_EMAIL)),
                Email.of(TestFixtures.USER_EMAIL),
                "Ana",
                "Pérez",
                TestFixtures.NOW);
    }

    private Reservation newReservation(IdempotencyKey key, Itinerary itinerary, List<Passenger> passengers) {
        return Reservation.create(user, key, itinerary, passengers, TestFixtures.NOW);
    }

    private Reservation newReservation(IdempotencyKey key) {
        return newReservation(key, TestFixtures.newItinerary(), TestFixtures.newPassengers());
    }

    @Test
    @DisplayName("inserts the reservation and assigns it an id and version 0")
    void insertsReservation() {
        Reservation saved = inTransaction(() -> adapter.save(newReservation(IdempotencyKey.newKey())));

        assertThat(saved.id()).isPresent();
        assertThat(saved.version()).isZero();
        assertThat(saved.status()).isEqualTo(ReservationStatus.PENDING);
        assertThat(countRows("reservation")).isEqualTo(1L);
        assertThat(countRows("itinerary")).isEqualTo(1L);
        assertThat(countRows("segment")).isEqualTo(1L);
        assertThat(countRows("passenger")).isEqualTo(1L);
        assertThat(countRows("reservation_passenger")).isEqualTo(1L);
    }

    @Test
    @DisplayName("the read rebuilds the whole aggregate, with the dates intact")
    void readsBackTheWholeAggregate() {
        IdempotencyKey key = IdempotencyKey.newKey();
        Reservation saved = inTransaction(() -> adapter.save(newReservation(key)));

        Optional<Reservation> found = inTransaction(() -> adapter.findById(saved.requireId()));

        assertThat(found).isPresent();
        Reservation reservation = found.get();
        assertThat(reservation.userId()).isEqualTo(user.requireId());
        assertThat(reservation.user().email()).isEqualTo(user.email());
        assertThat(reservation.idempotencyKey()).isEqualTo(key);
        assertThat(reservation.status()).isEqualTo(ReservationStatus.PENDING);
        assertThat(reservation.passengers()).singleElement().satisfies(passenger -> {
            assertThat(passenger.documentNumber()).contains("30123456");
            assertThat(passenger.birthDate()).isEqualTo(LocalDate.of(1990, 5, 20));
        });
        assertThat(reservation.itinerary().price()).isEqualTo(TestFixtures.price());
        // The columns are TIMESTAMP without time zone: if the conversion to UTC
        // were not consistent, the Instant would come back shifted.
        assertThat(reservation.itinerary().firstDeparture()).isEqualTo(TestFixtures.DEPARTURE);
        assertThat(reservation.createdAt()).isEqualTo(TestFixtures.NOW);
    }

    @Test
    @DisplayName("keeps the order of the legs in itinerary_segment.leg_order")
    void preservesSegmentOrder() {
        Reservation saved = inTransaction(() -> adapter.save(newReservation(
                IdempotencyKey.newKey(), TestFixtures.connectingItinerary(), TestFixtures.newPassengers())));

        Reservation found =
                inTransaction(() -> adapter.findById(saved.requireId())).orElseThrow();

        assertThat(found.itinerary().segments()).hasSize(2);
        assertThat(found.itinerary().origin()).isEqualTo(TestFixtures.EZE);
        assertThat(found.itinerary().destination()).isEqualTo(TestFixtures.MAD);
        assertThat(jdbcTemplate.queryForList(
                        "SELECT leg_order FROM itinerary_segment ORDER BY leg_order", Integer.class))
                .containsExactly(0, 1);
    }

    @Test
    @DisplayName("stores the dates in UTC, regardless of the server time zone")
    void storesTimestampsInUtc() {
        inTransaction(() -> adapter.save(newReservation(IdempotencyKey.newKey())));

        // The column is TIMESTAMP without time zone: what is stored has to be
        // the UTC clock of the Instant. If the itinerary were inserted through
        // one path (Hibernate) and the segment through another (native query)
        // with different conversions, the natural key of the segment would no
        // longer match and rows would be duplicated.
        assertThat(jdbcTemplate.queryForObject("SELECT flight_date::text FROM segment", String.class))
                .isEqualTo("2026-10-21 12:00:00");
        assertThat(jdbcTemplate.queryForObject("SELECT created_at::text FROM reservation", String.class))
                .isEqualTo("2026-10-01 12:00:00");
    }

    @Test
    @DisplayName("looks up by idempotency key within the user")
    void findsByIdempotencyKey() {
        IdempotencyKey key = IdempotencyKey.newKey();
        Reservation saved = inTransaction(() -> adapter.save(newReservation(key)));

        assertThat(inTransaction(() -> adapter.findByIdempotencyKey(user.requireId(), key)))
                .get()
                .satisfies(found -> assertThat(found.requireId()).isEqualTo(saved.requireId()));
        assertThat(inTransaction(() -> adapter.findByIdempotencyKey(user.requireId(), IdempotencyKey.newKey())))
                .isEmpty();
    }

    @Test
    @DisplayName("the same key from another user does not find someone else's reservation")
    void doesNotLeakAcrossUsers() {
        // Mitigation for T-16. The key travels in a header, and a header ends up
        // in the proxies' access logs; with a lookup by key alone, resending it
        // in a creation returned the owner's whole reservation, with the
        // passengers' documents inside.
        IdempotencyKey key = IdempotencyKey.newKey();
        inTransaction(() -> adapter.save(newReservation(key)));

        UserId otherUserId = UserId.of(insertUser(TestFixtures.OTHER_USER_EMAIL));

        assertThat(inTransaction(() -> adapter.findByIdempotencyKey(otherUserId, key)))
                .as("the other user's key resolves nothing here")
                .isEmpty();
    }

    @Test
    @DisplayName("two users can use the same key: uniqueness applies to the pair")
    void theSameKeyIsValidForTwoUsers() {
        IdempotencyKey key = IdempotencyKey.newKey();
        inTransaction(() -> adapter.save(newReservation(key)));

        User otherUser = User.of(
                UserId.of(insertUser(TestFixtures.OTHER_USER_EMAIL)),
                Email.of(TestFixtures.OTHER_USER_EMAIL),
                "Bruno",
                "Díaz",
                TestFixtures.NOW);

        inTransaction(() -> adapter.save(Reservation.create(
                otherUser, key, TestFixtures.connectingItinerary(), TestFixtures.newPassengers(), TestFixtures.NOW)));

        assertThat(countRows("reservation")).isEqualTo(2L);
    }

    @Test
    @DisplayName("returns empty if the id does not exist")
    void returnsEmptyForUnknownId() {
        assertThat(inTransaction(() -> adapter.findById(ReservationId.of(999_999L))))
                .isEmpty();
    }

    @Test
    @DisplayName("reuses the segment when two reservations share the same flight")
    void reusesSharedSegments() {
        inTransaction(() -> adapter.save(newReservation(IdempotencyKey.newKey())));
        inTransaction(() -> adapter.save(newReservation(
                IdempotencyKey.newKey(),
                TestFixtures.newItinerary(),
                List.of(TestFixtures.newPassenger("Juan", "30999888")))));

        assertThat(countRows("reservation")).isEqualTo(2L);
        // Two different itineraries (they have no natural key)...
        assertThat(countRows("itinerary")).isEqualTo(2L);
        // ...but a single shared segment.
        assertThat(countRows("segment")).isEqualTo(1L);
        assertThat(countRows("itinerary_segment")).isEqualTo(2L);
    }

    @Test
    @DisplayName("the passenger belongs to the reservation: the row is no longer reused by document")
    void doesNotReusePassengersAcrossReservations() {
        // This test said the opposite until the security remediation, and the
        // change is deliberate (T-06). The reuse crossed the trust boundary:
        // the creation response returned the STORED data, so sending another
        // person's document answered with their real first name, last name
        // and date of birth. And the other way around: registering a document
        // with fake data first imposed it on the legitimate reservation that
        // came later.
        //
        // The cost is one row per repeated passenger. Deduplication across
        // reservations is still desirable, but as an internal process, not as
        // an observable effect of the creation.
        inTransaction(() -> adapter.save(newReservation(IdempotencyKey.newKey())));
        Reservation second = inTransaction(() -> adapter.save(newReservation(
                IdempotencyKey.newKey(), TestFixtures.connectingItinerary(), TestFixtures.newPassengers())));

        assertThat(countRows("passenger")).isEqualTo(2L);
        assertThat(countRows("reservation_passenger")).isEqualTo(2L);
        assertThat(second.passengers())
                .singleElement()
                .satisfies(passenger -> assertThat(passenger.id()).isPresent());
    }

    @Test
    @DisplayName("the passenger document is not stored in plain text in the database")
    void encryptsTheDocumentAtRest() {
        // Mitigation for T-21. A pg_dump of 'passenger' was a dump of PII in
        // plain text, and the backup inherited the problem.
        inTransaction(() -> adapter.save(newReservation(IdempotencyKey.newKey())));

        String stored = jdbcTemplate.queryForObject("SELECT document_number FROM passenger", String.class);
        assertThat(stored)
                .as("what is in the column is ciphertext with a version prefix")
                .isNotNull()
                .startsWith("v1:")
                .doesNotContain("30123456");

        // And yet the application reads it: the encryption is transparent to
        // the mapping, not to whoever looks at the table.
        Reservation found = inTransaction(() -> adapter.findById(
                        ReservationId.of(jdbcTemplate.queryForObject("SELECT id FROM reservation", Long.class))))
                .orElseThrow();
        assertThat(found.passengers())
                .singleElement()
                .satisfies(passenger -> assertThat(passenger.documentNumber()).contains("30123456"));
    }

    @Test
    @DisplayName("a passenger without a document is inserted anyway")
    void insertsPassengerWithoutDocument() {
        Passenger withoutDocument = Passenger.newPassenger("Ana", "Pérez", LocalDate.of(1990, 5, 20), null);

        inTransaction(() -> adapter.save(
                newReservation(IdempotencyKey.newKey(), TestFixtures.newItinerary(), List.of(withoutDocument))));
        inTransaction(() -> adapter.save(
                newReservation(IdempotencyKey.newKey(), TestFixtures.connectingItinerary(), List.of(withoutDocument))));

        assertThat(countRows("passenger")).isEqualTo(2L);
    }

    @Test
    @DisplayName("saves a reservation with several passengers")
    void savesReservationWithSeveralPassengers() {
        Reservation saved = inTransaction(() -> adapter.save(newReservation(
                IdempotencyKey.newKey(),
                TestFixtures.newItinerary(),
                List.of(TestFixtures.newPassenger("Ana", "30123456"), TestFixtures.newPassenger("Juan", "30999888")))));

        Reservation found =
                inTransaction(() -> adapter.findById(saved.requireId())).orElseThrow();

        assertThat(found.passengers()).hasSize(2);
        assertThat(countRows("reservation_passenger")).isEqualTo(2L);
    }

    @Test
    @DisplayName("the UNIQUE on (app_user, idempotency_key) prevents the duplicate reservation")
    void rejectsDuplicateIdempotencyKey() {
        IdempotencyKey key = IdempotencyKey.newKey();
        inTransaction(() -> adapter.save(newReservation(key)));

        assertThatThrownBy(() -> inTransaction(() -> adapter.save(newReservation(key))))
                .isInstanceOf(DuplicateReservationException.class)
                .hasMessageContaining(key.toString());

        assertThat(countRows("reservation")).isEqualTo(1L);
    }

    @Test
    @DisplayName("the user foreign key is translated into UnknownUserException")
    void translatesUnknownUser() {
        // A user with an assigned id but whose row does not exist: that is what
        // would happen if it were deleted between the creation and the write of
        // the reservation.
        Reservation orphan = Reservation.create(
                User.of(UserId.of(999_999L), Email.of("ghost@example.com"), "Ghost", "No Row", TestFixtures.NOW),
                IdempotencyKey.newKey(),
                TestFixtures.newItinerary(),
                TestFixtures.newPassengers(),
                TestFixtures.NOW);

        assertThatThrownBy(() -> inTransaction(() -> adapter.save(orphan)))
                .isInstanceOf(UnknownUserException.class)
                .hasMessageContaining("999999");

        assertThat(countRows("reservation")).isZero();
    }

    @Test
    @DisplayName("the update increments the version and persists the new status")
    void updateIncrementsVersion() {
        Reservation saved = inTransaction(() -> adapter.save(newReservation(IdempotencyKey.newKey())));

        Reservation confirmed = inTransaction(() -> adapter.save(saved.confirm(TestFixtures.NOW)));

        assertThat(confirmed.version()).isEqualTo(1L);
        assertThat(confirmed.status()).isEqualTo(ReservationStatus.CONFIRMED);
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM reservation", String.class))
                .isEqualTo("CONFIRMED");
        assertThat(jdbcTemplate.queryForObject("SELECT version FROM reservation", Integer.class))
                .isEqualTo(1);
    }

    @Test
    @DisplayName("changing the itinerary creates a new one and reuses the segments that already existed")
    void updateWithNewItineraryReusesSegments() {
        Reservation saved = inTransaction(() -> adapter.save(newReservation(IdempotencyKey.newKey())));

        Reservation modified = inTransaction(
                () -> adapter.save(saved.changeItinerary(TestFixtures.connectingItinerary(), TestFixtures.NOW)));

        assertThat(modified.itinerary().destination()).isEqualTo(TestFixtures.MAD);
        assertThat(countRows("itinerary")).isEqualTo(2L);
        // EZE-SCL already existed; only SCL-MAD is added.
        assertThat(countRows("segment")).isEqualTo(2L);

        Reservation found =
                inTransaction(() -> adapter.findById(saved.requireId())).orElseThrow();
        assertThat(found.itinerary().segments()).hasSize(2);
    }

    @Test
    @DisplayName("cancelling is a soft delete: the row stays with its passengers")
    void cancellationKeepsTheRow() {
        Reservation saved = inTransaction(() -> adapter.save(newReservation(IdempotencyKey.newKey())));

        inTransaction(() -> adapter.save(saved.cancel(TestFixtures.NOW)));

        assertThat(countRows("reservation")).isEqualTo(1L);
        assertThat(countRows("reservation_passenger")).isEqualTo(1L);
        assertThat(jdbcTemplate.queryForObject("SELECT status FROM reservation", String.class))
                .isEqualTo("CANCELLED");
    }

    @Test
    @DisplayName("refuses to save over an outdated version")
    void rejectsStaleVersion() {
        Reservation saved = inTransaction(() -> adapter.save(newReservation(IdempotencyKey.newKey())));
        inTransaction(() -> adapter.save(saved.confirm(TestFixtures.NOW)));

        // 'saved' is still at version 0: it is the old read of another process.
        assertThatThrownBy(() -> inTransaction(() -> adapter.save(saved.cancel(TestFixtures.NOW))))
                .isInstanceOf(ConcurrentUpdateException.class)
                .hasMessageContaining("expected version 0, actual 1");

        assertThat(jdbcTemplate.queryForObject("SELECT status FROM reservation", String.class))
                .isEqualTo("CONFIRMED");
    }

    @Test
    @Timeout(60)
    @DisplayName("with concurrent writes on the same reservation, only one wins")
    void allowsOnlyOneConcurrentWriter() throws Exception {
        int writers = 4;
        Reservation saved = inTransaction(() -> adapter.save(newReservation(IdempotencyKey.newKey())));
        CyclicBarrier startTogether = new CyclicBarrier(writers);

        List<Callable<Boolean>> attempts = IntStream.range(0, writers)
                .<Callable<Boolean>>mapToObj(index -> () -> {
                    startTogether.await();
                    try {
                        // They all start from version 0: it is the scenario of
                        // two users modifying the same reservation at once.
                        inTransaction(() -> adapter.save(saved.confirm(TestFixtures.NOW)));
                        return true;
                    } catch (ConcurrentUpdateException e) {
                        return false;
                    }
                })
                .toList();

        long winners;
        try (ExecutorService pool = Executors.newFixedThreadPool(writers)) {
            List<Future<Boolean>> results = pool.invokeAll(attempts);
            winners = 0;
            for (Future<Boolean> result : results) {
                if (result.get()) {
                    winners++;
                }
            }
        }

        assertThat(winners).isEqualTo(1L);
        assertThat(jdbcTemplate.queryForObject("SELECT version FROM reservation", Integer.class))
                .isEqualTo(1);
    }

    @Test
    @Timeout(60)
    @DisplayName("two simultaneous reservations of the same flight do not duplicate the segment")
    void concurrentReservationsShareTheSameSegmentRow() throws Exception {
        int writers = 4;
        CyclicBarrier startTogether = new CyclicBarrier(writers);

        List<Callable<Reservation>> attempts = IntStream.range(0, writers)
                .<Callable<Reservation>>mapToObj(index -> () -> {
                    startTogether.await();
                    return inTransaction(() -> adapter.save(newReservation(
                            IdempotencyKey.newKey(),
                            TestFixtures.newItinerary(),
                            List.of(TestFixtures.newPassenger("Passenger" + index, "DOC" + index)))));
                })
                .toList();

        try (ExecutorService pool = Executors.newFixedThreadPool(writers)) {
            for (Future<Reservation> result : pool.invokeAll(attempts)) {
                // None of the reservations should fail because of the race on the segment.

                assertThat(result.get().id()).isPresent();
            }
        }

        assertThat(countRows("reservation")).isEqualTo(writers);
        assertThat(countRows("segment")).isEqualTo(1L);
    }
}
