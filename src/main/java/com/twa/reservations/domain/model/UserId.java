package com.twa.reservations.domain.model;

/**
 * Identifier of the user who owns the reservation.
 *
 * <p>It is a {@code long} because the data model uses {@code BIGSERIAL}. The
 * user is a separate aggregate: the reservation references it by id and never
 * modifies it.
 */
public record UserId(long value) {

    public UserId {
        if (value <= 0) {
            throw new IllegalArgumentException("The user id must be positive");
        }
    }

    public static UserId of(long value) {
        return new UserId(value);
    }

    @Override
    public String toString() {
        return Long.toString(value);
    }
}
