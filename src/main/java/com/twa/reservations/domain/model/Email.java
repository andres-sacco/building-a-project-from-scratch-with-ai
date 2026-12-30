package com.twa.reservations.domain.model;

import com.twa.reservations.domain.exception.InvalidUserException;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Email address of the user.
 *
 * <p>It is normalized to lowercase because the data model has a
 * {@code UNIQUE} constraint on {@code app_user.email}: without normalizing, the
 * same address with different capitalization would be stored twice.
 */
public record Email(String value) {

    private static final Pattern FORMAT = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]{2,}$");

    private static final int MAX_LENGTH = 150;

    public Email {
        if (value == null || value.isBlank()) {
            throw new InvalidUserException("The email is required");
        }
        value = value.trim().toLowerCase(Locale.ROOT);
        if (value.length() > MAX_LENGTH) {
            throw new InvalidUserException("The email cannot exceed %d characters".formatted(MAX_LENGTH));
        }
        if (!FORMAT.matcher(value).matches()) {
            throw new InvalidUserException("The email '%s' does not have a valid format".formatted(value));
        }
    }

    public static Email of(String value) {
        return new Email(value);
    }

    @Override
    public String toString() {
        return value;
    }
}
