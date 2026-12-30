package com.twa.reservations.domain.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.twa.reservations.domain.exception.InvalidAirportCodeException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

@DisplayName("AirportCode")
class AirportCodeTest {

    @Test
    @DisplayName("accepts a three-letter IATA code")
    void acceptsValidIataCode() {
        assertThat(AirportCode.of("EZE").value()).isEqualTo("EZE");
    }

    @Test
    @DisplayName("normalizes to uppercase and trims spaces")
    void normalizesInput() {
        assertThat(AirportCode.of("  eze ").value()).isEqualTo("EZE");
    }

    @Test
    @DisplayName("two codes with the same value are equal")
    void hasValueEquality() {
        assertThat(AirportCode.of("eze")).isEqualTo(AirportCode.of("EZE"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"EZ", "EZEE", "EZ1", "123", "E-E"})
    @DisplayName("rejects codes with an invalid format")
    void rejectsInvalidFormat(String code) {
        assertThatThrownBy(() -> AirportCode.of(code))
                .isInstanceOf(InvalidAirportCodeException.class)
                .hasMessageContaining("is not a valid IATA code");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   "})
    @DisplayName("rejects null or empty codes")
    void rejectsBlank(String code) {
        assertThatThrownBy(() -> AirportCode.of(code))
                .isInstanceOf(InvalidAirportCodeException.class)
                .hasMessageContaining("required");
    }
}
