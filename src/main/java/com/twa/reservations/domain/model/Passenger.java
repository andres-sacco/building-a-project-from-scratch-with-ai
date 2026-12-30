package com.twa.reservations.domain.model;

import com.twa.reservations.domain.exception.InvalidPassengerException;
import java.time.LocalDate;
import java.util.Objects;
import java.util.Optional;

/**
 * Person who travels.
 *
 * <p>It is an entity reusable across reservations (N:M relationship with the
 * reservation through {@code reservation_passenger}): the same person can appear in
 * several reservations, and a reservation can carry several passengers.
 *
 * <p>The document is optional (some passengers have no document on file, which
 * is why the column allows nulls) but, when present, the data model declares
 * it {@code UNIQUE}: it is the natural key that lets the same passenger be
 * recognized in a later reservation instead of being duplicated.
 *
 * @param id empty while the passenger is not persisted
 */
public record Passenger(
        Optional<PassengerId> id,
        String firstName,
        String lastName,
        LocalDate birthDate,
        Optional<String> documentNumber) {

    /** Sanity bound: discards birth dates that are clearly wrong. */
    private static final LocalDate EARLIEST_BIRTH_DATE = LocalDate.of(1900, 1, 1);

    private static final int MAX_DOCUMENT_LENGTH = 50;

    public Passenger {
        Objects.requireNonNull(id, "The id is required (use Optional.empty() if not assigned)");
        Objects.requireNonNull(documentNumber, "The document is required (use Optional.empty() if there is none)");
        firstName = requireText(firstName, "first name");
        lastName = requireText(lastName, "last name");

        if (birthDate == null) {
            throw new InvalidPassengerException("The passenger birth date is required");
        }
        if (birthDate.isBefore(EARLIEST_BIRTH_DATE)) {
            throw new InvalidPassengerException("The birth date %s is earlier than the minimum allowed (%s)"
                    .formatted(birthDate, EARLIEST_BIRTH_DATE));
        }

        Optional<String> normalizedDocument = documentNumber.map(String::trim);
        if (normalizedDocument.filter(String::isBlank).isPresent()) {
            throw new InvalidPassengerException("The document, if provided, cannot be empty");
        }
        if (normalizedDocument
                .filter(document -> document.length() > MAX_DOCUMENT_LENGTH)
                .isPresent()) {
            throw new InvalidPassengerException(
                    "The document cannot exceed %d characters".formatted(MAX_DOCUMENT_LENGTH));
        }
        documentNumber = normalizedDocument;
    }

    /** New passenger, without an id yet. */
    public static Passenger newPassenger(
            String firstName, String lastName, LocalDate birthDate, String documentNumber) {
        return new Passenger(Optional.empty(), firstName, lastName, birthDate, Optional.ofNullable(documentNumber));
    }

    /** Already persisted passenger. */
    public static Passenger existing(
            PassengerId id, String firstName, String lastName, LocalDate birthDate, String documentNumber) {
        return new Passenger(Optional.of(id), firstName, lastName, birthDate, Optional.ofNullable(documentNumber));
    }

    public String fullName() {
        return firstName + " " + lastName;
    }

    /** {@code true} if the birth date is after the given day. */
    public boolean isBornAfter(LocalDate reference) {
        return birthDate.isAfter(Objects.requireNonNull(reference, "The reference date is required"));
    }

    /**
     * Key used to decide whether two passengers are the same person.
     *
     * <p>If there is a document, the document wins (it is the natural key of the
     * data model). If not, it falls back to full name plus birth date, which is
     * the only thing left to detect a duplicate within the same reservation.
     */
    public String identityKey() {
        return documentNumber
                .map(document -> "doc:" + document)
                .orElseGet(() -> "name:%s|%s|%s".formatted(firstName, lastName, birthDate));
    }

    private static String requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new InvalidPassengerException("The passenger %s is required".formatted(field));
        }
        return value.trim();
    }
}
