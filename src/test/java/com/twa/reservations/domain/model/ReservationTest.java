package com.twa.reservations.domain.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.twa.reservations.domain.exception.InvalidReservationException;
import com.twa.reservations.domain.exception.ItineraryAlreadyDepartedException;
import com.twa.reservations.domain.exception.ReservationAlreadyCancelledException;
import com.twa.reservations.domain.exception.ReservationNotModifiableException;
import com.twa.reservations.support.TestFixtures;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

@DisplayName("Reservation (aggregate)")
class ReservationTest {

    @Nested
    @DisplayName("creation")
    class Creation {

        @Test
        @DisplayName("starts pending, without an id, at version 0, and with the audit dates at the current instant")
        void createsPendingReservation() {
            Reservation reservation = TestFixtures.newReservation();

            assertThat(reservation.id()).isEmpty();
            assertThat(reservation.status()).isEqualTo(ReservationStatus.PENDING);
            assertThat(reservation.status().isActive()).isTrue();
            assertThat(reservation.version()).isZero();
            assertThat(reservation.user()).isEqualTo(TestFixtures.storedUser());
            // The two sides of the same user: the id for events, the email for the API.
            assertThat(reservation.userId()).isEqualTo(TestFixtures.USER_ID);
            assertThat(reservation.user().email().value()).isEqualTo(TestFixtures.USER_EMAIL);
            assertThat(reservation.idempotencyKey()).isEqualTo(TestFixtures.IDEMPOTENCY_KEY);
            assertThat(reservation.createdAt()).isEqualTo(TestFixtures.NOW);
            assertThat(reservation.updatedAt()).isEqualTo(TestFixtures.NOW);
            assertThat(reservation.passengers()).hasSize(1);
        }

        @Test
        @DisplayName("accepts several passengers")
        void acceptsSeveralPassengers() {
            Reservation reservation = Reservation.create(
                    TestFixtures.storedUser(),
                    TestFixtures.IDEMPOTENCY_KEY,
                    TestFixtures.newItinerary(),
                    List.of(
                            TestFixtures.newPassenger("Ana", "30123456"),
                            TestFixtures.newPassenger("Juan", "30999888")),
                    TestFixtures.NOW);

            assertThat(reservation.passengers()).hasSize(2);
        }

        @Test
        @DisplayName("rejects a reservation without passengers")
        void rejectsReservationWithoutPassengers() {
            assertThatThrownBy(() -> Reservation.create(
                            TestFixtures.storedUser(),
                            TestFixtures.IDEMPOTENCY_KEY,
                            TestFixtures.newItinerary(),
                            List.of(),
                            TestFixtures.NOW))
                    .isInstanceOf(InvalidReservationException.class)
                    .hasMessageContaining("at least one passenger");
        }

        @Test
        @DisplayName("rejects the same passenger repeated")
        void rejectsDuplicatePassengers() {
            assertThatThrownBy(() -> Reservation.create(
                            TestFixtures.storedUser(),
                            TestFixtures.IDEMPOTENCY_KEY,
                            TestFixtures.newItinerary(),
                            List.of(
                                    TestFixtures.newPassenger("Ana", "30123456"),
                                    TestFixtures.newPassenger("Other Name", "30123456")),
                            TestFixtures.NOW))
                    .isInstanceOf(InvalidReservationException.class)
                    .hasMessageContaining("more than once");
        }

        @Test
        @DisplayName("rejects a passenger with a future birth date")
        void rejectsPassengerBornInTheFuture() {
            Passenger unborn = Passenger.newPassenger("Baby", "Pérez", LocalDate.of(2026, 12, 1), "40000000");

            assertThatThrownBy(() -> Reservation.create(
                            TestFixtures.storedUser(),
                            TestFixtures.IDEMPOTENCY_KEY,
                            TestFixtures.newItinerary(),
                            List.of(unborn),
                            TestFixtures.NOW))
                    .isInstanceOf(InvalidReservationException.class)
                    .hasMessageContaining("in the future");
        }

        @Test
        @DisplayName("rejects booking an itinerary whose first leg has already departed")
        void rejectsDepartedItinerary() {
            assertThatThrownBy(() -> Reservation.create(
                            TestFixtures.storedUser(),
                            TestFixtures.IDEMPOTENCY_KEY,
                            TestFixtures.departedItinerary(),
                            TestFixtures.newPassengers(),
                            TestFixtures.NOW))
                    .isInstanceOf(ItineraryAlreadyDepartedException.class)
                    .hasMessageContaining("already departed");
        }

        @Test
        @DisplayName("requires user, idempotency key, itinerary, passengers, and instant")
        void rejectsNulls() {
            assertThatNullPointerException()
                    .isThrownBy(() -> Reservation.create(
                            null,
                            TestFixtures.IDEMPOTENCY_KEY,
                            TestFixtures.newItinerary(),
                            TestFixtures.newPassengers(),
                            TestFixtures.NOW));
            assertThatNullPointerException()
                    .isThrownBy(() -> Reservation.create(
                            TestFixtures.storedUser(),
                            null,
                            TestFixtures.newItinerary(),
                            TestFixtures.newPassengers(),
                            TestFixtures.NOW));
            assertThatNullPointerException()
                    .isThrownBy(() -> Reservation.create(
                            TestFixtures.storedUser(),
                            TestFixtures.IDEMPOTENCY_KEY,
                            null,
                            TestFixtures.newPassengers(),
                            TestFixtures.NOW));
            assertThatNullPointerException()
                    .isThrownBy(() -> Reservation.create(
                            TestFixtures.storedUser(),
                            TestFixtures.IDEMPOTENCY_KEY,
                            TestFixtures.newItinerary(),
                            null,
                            TestFixtures.NOW));
            assertThatNullPointerException()
                    .isThrownBy(() -> Reservation.create(
                            TestFixtures.storedUser(),
                            TestFixtures.IDEMPOTENCY_KEY,
                            TestFixtures.newItinerary(),
                            TestFixtures.newPassengers(),
                            null));
        }
    }

    @Nested
    @DisplayName("confirmation")
    class Confirmation {

        @Test
        @DisplayName("moves from PENDING to CONFIRMED and updates updatedAt")
        void confirmsPendingReservation() {
            Reservation pending = TestFixtures.storedReservation(2L);
            Instant later = TestFixtures.NOW.plus(Duration.ofHours(1));

            Reservation confirmed = pending.confirm(later);

            assertThat(confirmed.status()).isEqualTo(ReservationStatus.CONFIRMED);
            assertThat(confirmed.updatedAt()).isEqualTo(later);
            assertThat(confirmed.createdAt()).isEqualTo(pending.createdAt());
            // The version is incremented by persistence, not by the domain.
            assertThat(confirmed.version()).isEqualTo(2L);
            assertThat(pending.status()).isEqualTo(ReservationStatus.PENDING);
        }

        @Test
        @DisplayName("rejects confirming a reservation that is not pending")
        void rejectsNonPendingReservation() {
            assertThatThrownBy(() -> TestFixtures.storedReservation(0L, ReservationStatus.CONFIRMED)
                            .confirm(TestFixtures.NOW))
                    .isInstanceOf(ReservationNotModifiableException.class)
                    .hasMessageContaining("CONFIRMED");

            assertThatThrownBy(() -> TestFixtures.storedReservation(0L, ReservationStatus.CANCELLED)
                            .confirm(TestFixtures.NOW))
                    .isInstanceOf(ReservationNotModifiableException.class)
                    .hasMessageContaining("CANCELLED");
        }

        @Test
        @DisplayName("rejects confirming when the itinerary has already started")
        void rejectsAfterDeparture() {
            assertThatThrownBy(() -> TestFixtures.storedReservation(0L).confirm(TestFixtures.DEPARTURE))
                    .isInstanceOf(ItineraryAlreadyDepartedException.class)
                    .hasMessageContaining("confirm");
        }
    }

    @Nested
    @DisplayName("modification")
    class Modification {

        private final Itinerary otherItinerary = TestFixtures.connectingItinerary();

        @Test
        @DisplayName("changes the itinerary, keeps status, createdAt, and version")
        void changesItinerary() {
            Reservation original = TestFixtures.storedReservation(4L, ReservationStatus.CONFIRMED);
            Instant later = TestFixtures.NOW.plus(Duration.ofDays(1));

            Reservation modified = original.changeItinerary(otherItinerary, later);

            assertThat(modified.itinerary()).isEqualTo(otherItinerary);
            assertThat(modified.itinerary().destination()).isEqualTo(TestFixtures.MAD);
            assertThat(modified.updatedAt()).isEqualTo(later);
            assertThat(modified.createdAt()).isEqualTo(original.createdAt());
            assertThat(modified.status()).isEqualTo(ReservationStatus.CONFIRMED);
            assertThat(modified.version()).isEqualTo(4L);
        }

        @Test
        @DisplayName("a pending reservation can be modified")
        void allowsModifyingPendingReservation() {
            assertThat(TestFixtures.storedReservation(0L)
                            .changeItinerary(otherItinerary, TestFixtures.NOW)
                            .status())
                    .isEqualTo(ReservationStatus.PENDING);
        }

        @Test
        @DisplayName("does not modify the original instance")
        void doesNotMutateOriginal() {
            Reservation original = TestFixtures.storedReservation(0L);

            original.changeItinerary(otherItinerary, TestFixtures.NOW);

            assertThat(original.itinerary().destination()).isEqualTo(TestFixtures.SCL);
        }

        @Test
        @DisplayName("rejects modifying a cancelled reservation")
        void rejectsCancelledReservation() {
            assertThatThrownBy(() -> TestFixtures.storedReservation(0L, ReservationStatus.CANCELLED)
                            .changeItinerary(otherItinerary, TestFixtures.NOW))
                    .isInstanceOf(ReservationNotModifiableException.class)
                    .hasMessageContaining("CANCELLED");
        }

        @Test
        @DisplayName("rejects modifying a reservation whose itinerary has already started")
        void rejectsAlreadyDepartedReservation() {
            Instant afterDeparture = TestFixtures.DEPARTURE.plus(Duration.ofHours(1));

            assertThatThrownBy(() -> TestFixtures.storedReservation(0L).changeItinerary(otherItinerary, afterDeparture))
                    .isInstanceOf(ItineraryAlreadyDepartedException.class)
                    .hasMessageContaining("modify");
        }

        @Test
        @DisplayName("rejects changing to an itinerary that has already departed")
        void rejectsDepartedNewItinerary() {
            assertThatThrownBy(() -> TestFixtures.storedReservation(0L)
                            .changeItinerary(TestFixtures.departedItinerary(), TestFixtures.NOW))
                    .isInstanceOf(ItineraryAlreadyDepartedException.class)
                    .hasMessageContaining("already departed");
        }
    }

    @Nested
    @DisplayName("cancellation")
    class Cancellation {

        @Test
        @DisplayName("moves to CANCELLED keeping the rest of the state")
        void cancels() {
            Reservation original = TestFixtures.storedReservation(2L, ReservationStatus.CONFIRMED);
            Instant later = TestFixtures.NOW.plus(Duration.ofHours(5));

            Reservation cancelled = original.cancel(later);

            assertThat(cancelled.status()).isEqualTo(ReservationStatus.CANCELLED);
            assertThat(cancelled.status().isActive()).isFalse();
            assertThat(cancelled.updatedAt()).isEqualTo(later);
            assertThat(cancelled.itinerary()).isEqualTo(original.itinerary());
            assertThat(cancelled.passengers()).isEqualTo(original.passengers());
            assertThat(cancelled.version()).isEqualTo(2L);
            assertThat(original.status()).isEqualTo(ReservationStatus.CONFIRMED);
        }

        @Test
        @DisplayName("a pending reservation can be cancelled")
        void cancelsPendingReservation() {
            assertThat(TestFixtures.storedReservation(0L)
                            .cancel(TestFixtures.NOW)
                            .status())
                    .isEqualTo(ReservationStatus.CANCELLED);
        }

        @Test
        @DisplayName("rejects cancelling twice")
        void rejectsDoubleCancellation() {
            assertThatThrownBy(() -> TestFixtures.storedReservation(0L, ReservationStatus.CANCELLED)
                            .cancel(TestFixtures.NOW))
                    .isInstanceOf(ReservationAlreadyCancelledException.class)
                    .hasMessageContaining("10");
        }

        @Test
        @DisplayName("rejects cancelling a reservation whose itinerary has already started")
        void rejectsAfterDeparture() {
            assertThatThrownBy(() -> TestFixtures.storedReservation(0L).cancel(TestFixtures.DEPARTURE))
                    .isInstanceOf(ItineraryAlreadyDepartedException.class)
                    .hasMessageContaining("cancel");
        }
    }

    @Nested
    @DisplayName("identity, rehydration, and versioning")
    class IdentityAndVersioning {

        @Test
        @DisplayName("requireId fails while the reservation is not persisted")
        void requireIdFailsBeforePersisting() {
            Reservation unsaved = TestFixtures.newReservation();

            assertThatThrownBy(unsaved::requireId)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("does not have an id assigned yet");
        }

        @Test
        @DisplayName("withId assigns the id returned by the database")
        void withIdAssignsGeneratedId() {
            Reservation saved = TestFixtures.newReservation().withId(ReservationId.of(42L));

            assertThat(saved.id()).contains(ReservationId.of(42L));
            assertThat(saved.requireId().value()).isEqualTo(42L);
        }

        @Test
        @DisplayName("rehydrate requires an id and at least one passenger")
        void rehydrateRequiresIdAndPassengers() {
            assertThatNullPointerException()
                    .isThrownBy(() -> Reservation.rehydrate(
                            null,
                            TestFixtures.storedUser(),
                            TestFixtures.IDEMPOTENCY_KEY,
                            TestFixtures.newItinerary(),
                            TestFixtures.newPassengers(),
                            ReservationStatus.PENDING,
                            TestFixtures.NOW,
                            TestFixtures.NOW,
                            0L));

            assertThatThrownBy(() -> Reservation.rehydrate(
                            TestFixtures.RESERVATION_ID,
                            TestFixtures.storedUser(),
                            TestFixtures.IDEMPOTENCY_KEY,
                            TestFixtures.newItinerary(),
                            List.of(),
                            ReservationStatus.PENDING,
                            TestFixtures.NOW,
                            TestFixtures.NOW,
                            0L))
                    .isInstanceOf(InvalidReservationException.class)
                    .hasMessageContaining("has no passengers");
        }

        @Test
        @DisplayName("rehydrate does not apply the creation rules, so historical reservations can be read")
        void rehydrateSkipsCreationRules() {
            Reservation historical = Reservation.rehydrate(
                    TestFixtures.RESERVATION_ID,
                    TestFixtures.storedUser(),
                    TestFixtures.IDEMPOTENCY_KEY,
                    TestFixtures.departedItinerary(),
                    TestFixtures.newPassengers(),
                    ReservationStatus.CONFIRMED,
                    TestFixtures.NOW,
                    TestFixtures.NOW,
                    3L);

            assertThat(historical.itinerary().hasDeparted(TestFixtures.NOW)).isTrue();
            assertThat(historical.version()).isEqualTo(3L);
        }

        @Test
        @DisplayName("withVersion reflects the stored version")
        void withVersionKeepsRestOfState() {
            Reservation versioned = TestFixtures.storedReservation(1L).withVersion(3L);

            assertThat(versioned.version()).isEqualTo(3L);
            assertThat(versioned.status()).isEqualTo(ReservationStatus.PENDING);
        }

        @Test
        @DisplayName("rejects negative versions")
        void rejectsNegativeVersion() {
            assertThatThrownBy(() -> TestFixtures.storedReservation(0L).withVersion(-1L))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("withPassengers replaces the passengers with the already persisted ones")
        void withPassengersReplacesResolvedPassengers() {
            Reservation unsaved = TestFixtures.newReservation();

            Reservation resolved = unsaved.withPassengers(List.of(TestFixtures.existingPassenger(7L)));

            assertThat(resolved.passengers())
                    .singleElement()
                    .satisfies(passenger -> assertThat(passenger.id()).contains(PassengerId.of(7L)));
        }

        @Test
        @DisplayName("withPassengers requires the same number of passengers")
        void withPassengersValidatesSize() {
            Reservation unsaved = TestFixtures.newReservation();

            assertThatThrownBy(() -> unsaved.withPassengers(List.of()))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("same size");
        }

        @Test
        @DisplayName("withItinerary replaces the itinerary with the already persisted one")
        void withItineraryReplacesPersistedItinerary() {
            Reservation resolved = TestFixtures.newReservation().withItinerary(TestFixtures.existingItinerary(9L));

            assertThat(resolved.itinerary().id()).contains(ItineraryId.of(9L));
        }

        @Test
        @DisplayName("the identity is the idempotency key, which exists before persisting")
        void identityIsTheIdempotencyKey() {
            Reservation unsaved = TestFixtures.newReservation();
            Reservation saved = unsaved.withId(ReservationId.of(42L));
            Reservation cancelled = saved.cancel(TestFixtures.NOW);

            assertThat(unsaved).isEqualTo(saved).isEqualTo(cancelled).hasSameHashCodeAs(saved);
            assertThat(unsaved)
                    .isNotEqualTo(Reservation.create(
                            TestFixtures.storedUser(),
                            IdempotencyKey.newKey(),
                            TestFixtures.newItinerary(),
                            TestFixtures.newPassengers(),
                            TestFixtures.NOW));
        }

        @Test
        @DisplayName("the list of passengers is immutable from the outside")
        void passengersAreImmutable() {
            Reservation reservation = TestFixtures.newReservation();

            assertThatThrownBy(() -> reservation.passengers().clear())
                    .isInstanceOf(UnsupportedOperationException.class);
        }
    }
}
