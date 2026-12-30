package com.twa.reservations.domain.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.twa.reservations.domain.exception.InvalidPassengerException;
import java.time.LocalDate;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

@DisplayName("Passenger")
class PassengerTest {

    private static final LocalDate BIRTH_DATE = LocalDate.of(1990, 5, 20);

    @Test
    @DisplayName("a new passenger has no id")
    void newPassengerHasNoId() {
        assertThat(Passenger.newPassenger("Ana", "Pérez", BIRTH_DATE, "30123456")
                        .id())
                .isEmpty();
    }

    @Test
    @DisplayName("normalizes spaces and exposes the full name")
    void normalizesInput() {
        Passenger passenger = Passenger.newPassenger("  Ana ", " Pérez", BIRTH_DATE, " 30123456 ");

        assertThat(passenger.firstName()).isEqualTo("Ana");
        assertThat(passenger.lastName()).isEqualTo("Pérez");
        assertThat(passenger.documentNumber()).contains("30123456");
        assertThat(passenger.fullName()).isEqualTo("Ana Pérez");
    }

    @Test
    @DisplayName("allows passengers without a document, like the data model column")
    void allowsPassengerWithoutDocument() {
        Passenger passenger = Passenger.newPassenger("Ana", "Pérez", BIRTH_DATE, null);

        assertThat(passenger.documentNumber()).isEmpty();
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   "})
    @DisplayName("requires first and last name")
    void rejectsMissingNames(String value) {
        assertThatThrownBy(() -> Passenger.newPassenger(value, "Pérez", BIRTH_DATE, "1"))
                .isInstanceOf(InvalidPassengerException.class)
                .hasMessageContaining("first name");
        assertThatThrownBy(() -> Passenger.newPassenger("Ana", value, BIRTH_DATE, "1"))
                .isInstanceOf(InvalidPassengerException.class)
                .hasMessageContaining("last name");
    }

    @Test
    @DisplayName("requires a birth date and rejects absurd dates")
    void validatesBirthDate() {
        assertThatThrownBy(() -> Passenger.newPassenger("Ana", "Pérez", null, "1"))
                .isInstanceOf(InvalidPassengerException.class)
                .hasMessageContaining("birth date");
        assertThatThrownBy(() -> Passenger.newPassenger("Ana", "Pérez", LocalDate.of(1899, 12, 31), "1"))
                .isInstanceOf(InvalidPassengerException.class)
                .hasMessageContaining("earlier than the minimum");
    }

    @Test
    @DisplayName("rejects a blank document or one longer than the column")
    void validatesDocument() {
        assertThatThrownBy(() -> Passenger.newPassenger("Ana", "Pérez", BIRTH_DATE, "   "))
                .isInstanceOf(InvalidPassengerException.class)
                .hasMessageContaining("cannot be empty");
        assertThatThrownBy(() -> Passenger.newPassenger("Ana", "Pérez", BIRTH_DATE, "1".repeat(51)))
                .isInstanceOf(InvalidPassengerException.class)
                .hasMessageContaining("50 characters");
    }

    @Test
    @DisplayName("requires explicit id and document in the canonical constructor")
    void rejectsNullOptionals() {
        assertThatNullPointerException()
                .isThrownBy(() -> new Passenger(null, "Ana", "Pérez", BIRTH_DATE, Optional.of("1")));
        assertThatNullPointerException()
                .isThrownBy(() -> new Passenger(Optional.empty(), "Ana", "Pérez", BIRTH_DATE, null));
    }

    @Test
    @DisplayName("isBornAfter compares against the reference date")
    void detectsFutureBirthDate() {
        Passenger passenger = Passenger.newPassenger("Ana", "Pérez", LocalDate.of(2026, 10, 2), null);

        assertThat(passenger.isBornAfter(LocalDate.of(2026, 10, 1))).isTrue();
        assertThat(passenger.isBornAfter(LocalDate.of(2026, 10, 2))).isFalse();
    }

    @Test
    @DisplayName("with a document, the identity is the document")
    void identityIsTheDocumentWhenPresent() {
        Passenger ana = Passenger.newPassenger("Ana", "Pérez", BIRTH_DATE, "30123456");
        Passenger samePersonOtherName = Passenger.newPassenger("Anita", "Pérez", BIRTH_DATE, "30123456");
        Passenger otherPerson = Passenger.newPassenger("Ana", "Pérez", BIRTH_DATE, "99999999");

        assertThat(ana.identityKey()).isEqualTo(samePersonOtherName.identityKey());
        assertThat(ana.identityKey()).isNotEqualTo(otherPerson.identityKey());
    }

    @Test
    @DisplayName("without a document, the identity falls back to first name, last name, and birth date")
    void identityFallsBackToNameAndBirthDate() {
        Passenger ana = Passenger.newPassenger("Ana", "Pérez", BIRTH_DATE, null);
        Passenger sameAna = Passenger.newPassenger("Ana", "Pérez", BIRTH_DATE, null);
        Passenger otherBirthDate = Passenger.newPassenger("Ana", "Pérez", LocalDate.of(1991, 5, 20), null);

        assertThat(ana.identityKey()).isEqualTo(sameAna.identityKey());
        assertThat(ana.identityKey()).isNotEqualTo(otherBirthDate.identityKey());
    }
}
