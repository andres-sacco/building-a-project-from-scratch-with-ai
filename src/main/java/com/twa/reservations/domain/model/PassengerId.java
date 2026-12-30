package com.twa.reservations.domain.model;

/** Identifier of the passenger ({@code BIGSERIAL} in the data model). */
public record PassengerId(long value) {

    public PassengerId {
        if (value <= 0) {
            throw new IllegalArgumentException("The passenger id must be positive");
        }
    }

    public static PassengerId of(long value) {
        return new PassengerId(value);
    }

    @Override
    public String toString() {
        return Long.toString(value);
    }
}
