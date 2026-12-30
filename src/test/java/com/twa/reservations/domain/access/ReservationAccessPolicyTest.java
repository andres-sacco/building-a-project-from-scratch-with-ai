package com.twa.reservations.domain.access;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.twa.reservations.domain.model.Email;
import com.twa.reservations.domain.model.Reservation;
import com.twa.reservations.support.TestFixtures;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * The business rule "a reservation belongs to a single user", tested without
 * starting anything.
 *
 * <p>That this test needs neither a Spring context nor a token is the point of
 * having the policy in the domain: resource authorization can be reasoned
 * about and verified with five objects and no framework.
 */
@DisplayName("Reservation access policy")
class ReservationAccessPolicyTest {

    private final Reservation reservation = TestFixtures.storedReservation(0L);

    @Nested
    @DisplayName("Reading and writing a reservation")
    class SingleReservation {

        @Test
        @DisplayName("the owner reaches their reservation")
        void ownerCanReachTheirOwnReservation() {
            assertThat(ReservationAccessPolicy.canRead(TestFixtures.owner(), reservation))
                    .isTrue();
            assertThat(ReservationAccessPolicy.canWrite(TestFixtures.owner(), reservation))
                    .isTrue();
            assertThat(ReservationAccessPolicy.isOwner(TestFixtures.owner(), reservation))
                    .isTrue();
        }

        @Test
        @DisplayName("another owner does not reach it, neither to read nor to write")
        void strangersCannot() {
            assertThat(ReservationAccessPolicy.canRead(TestFixtures.stranger(), reservation))
                    .isFalse();
            assertThat(ReservationAccessPolicy.canWrite(TestFixtures.stranger(), reservation))
                    .isFalse();
            assertThat(ReservationAccessPolicy.isOwner(TestFixtures.stranger(), reservation))
                    .isFalse();
        }

        @Test
        @DisplayName("backoffice reaches other users' reservations, and that does not make it their owner")
        void backofficeReachesButDoesNotOwn() {
            assertThat(ReservationAccessPolicy.canRead(TestFixtures.backoffice(), reservation))
                    .isTrue();
            assertThat(ReservationAccessPolicy.canWrite(TestFixtures.backoffice(), reservation))
                    .isTrue();
            assertThat(ReservationAccessPolicy.isOwner(TestFixtures.backoffice(), reservation))
                    .as("the privilege does not make it the owner: the audit log must be able to tell them apart")
                    .isFalse();
        }

        @Test
        @DisplayName("the email is compared normalized: identity does not depend on capitalization")
        void identityIsCaseInsensitive() {
            Actor shouting = Actor.customer(
                    Email.of(TestFixtures.USER_EMAIL.toUpperCase(java.util.Locale.ROOT)), "Ana", "Pérez");

            assertThat(ReservationAccessPolicy.isOwner(shouting, reservation)).isTrue();
        }
    }

    @Nested
    @DisplayName("List scope")
    class Listing {

        @Test
        @DisplayName("the owner gets their own filter imposed even if they ask for none")
        void customerAlwaysGetsTheirOwnScope() {
            assertThat(ReservationAccessPolicy.ownerFilterFor(TestFixtures.owner(), Optional.empty()))
                    .contains(Email.of(TestFixtures.USER_EMAIL));
        }

        @Test
        @DisplayName("asking for one's own email is valid, though redundant")
        void customerMayAskForTheirOwnScope() {
            assertThat(ReservationAccessPolicy.ownerFilterFor(
                            TestFixtures.owner(), Optional.of(Email.of(TestFixtures.USER_EMAIL))))
                    .contains(Email.of(TestFixtures.USER_EMAIL));
        }

        @Test
        @DisplayName("asking for someone else's is rejected: here the 403 reveals nothing the client does not know")
        void customerMayNotAskForSomeoneElse() {
            assertThatThrownBy(() -> ReservationAccessPolicy.ownerFilterFor(
                            TestFixtures.owner(), Optional.of(Email.of(TestFixtures.OTHER_USER_EMAIL))))
                    .isInstanceOf(ReservationAccessDeniedException.class);
        }

        @Test
        @DisplayName("backoffice can filter by anyone, or by no one")
        void backofficeChooses() {
            assertThat(ReservationAccessPolicy.ownerFilterFor(
                            TestFixtures.backoffice(), Optional.of(Email.of(TestFixtures.USER_EMAIL))))
                    .contains(Email.of(TestFixtures.USER_EMAIL));
            assertThat(ReservationAccessPolicy.ownerFilterFor(TestFixtures.backoffice(), Optional.empty()))
                    .as("seeing everything is an explicit privilege, not anyone's default")
                    .isEmpty();
        }
    }

    @Test
    @DisplayName("does not accept null arguments: an access decision is not made with missing data")
    void rejectsNulls() {
        assertThatThrownBy(() -> ReservationAccessPolicy.canRead(null, reservation))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ReservationAccessPolicy.canRead(TestFixtures.owner(), null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ReservationAccessPolicy.ownerFilterFor(TestFixtures.owner(), null))
                .isInstanceOf(NullPointerException.class);
    }
}
