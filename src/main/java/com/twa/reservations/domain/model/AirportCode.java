package com.twa.reservations.domain.model;

import com.twa.reservations.domain.exception.InvalidAirportCodeException;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * IATA airport code (three letters). The value object only validates the
 * <em>format</em>; whether the airport actually exists is a rule that needs
 * to query the airport master data and lives in the application layer,
 * behind a port.
 */
public record AirportCode(String value) {

    private static final Pattern IATA = Pattern.compile("^[A-Z]{3}$");

    public AirportCode {
        if (value == null || value.isBlank()) {
            throw new InvalidAirportCodeException("The airport code is required");
        }
        value = value.trim().toUpperCase(Locale.ROOT);
        if (!IATA.matcher(value).matches()) {
            throw new InvalidAirportCodeException(
                    "The airport code '%s' is not a valid IATA code (3 letters)".formatted(value));
        }
    }

    public static AirportCode of(String value) {
        return new AirportCode(value);
    }

    @Override
    public String toString() {
        return value;
    }
}
