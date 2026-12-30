package com.twa.reservations.domain.model;

import com.twa.reservations.domain.exception.InvalidUserException;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * User who operates the system and owns their reservations.
 *
 * <p>It is an aggregate of its own: the reservation references it by
 * {@link UserId}.
 *
 * <p>Its business identity is the {@link Email}, not the id: the data model
 * declares it {@code UNIQUE} and that is what lets the same person be
 * recognized in a later reservation instead of being duplicated. The database
 * assigns the id.
 *
 * <p>Of the lifecycle, only registration exists, and it happens as part of
 * booking: deletion and profile changes are out of this scope.
 *
 * @param id           empty while the user is not persisted
 * @param registeredAt registration date; assigned by default by the data model
 */
public record User(Optional<UserId> id, Email email, String firstName, String lastName, Instant registeredAt) {

    public User {
        Objects.requireNonNull(id, "The id is required (use Optional.empty() if not assigned)");
        Objects.requireNonNull(email, "The email is required");
        Objects.requireNonNull(registeredAt, "The registration date is required");
        firstName = requireText(firstName, "first name");
        lastName = requireText(lastName, "last name");
    }

    public static User of(UserId id, Email email, String firstName, String lastName, Instant registeredAt) {
        return new User(Optional.of(id), email, firstName, lastName, registeredAt);
    }

    /**
     * User not persisted yet: a candidate for registration.
     *
     * <p>Same pattern as {@code Segment.newSegment} and
     * {@code Passenger.newPassenger}: the outbound adapter takes care of
     * reusing the row that already exists for that email, or creating it.
     */
    public static User newUser(Email email, String firstName, String lastName, Instant registeredAt) {
        return new User(Optional.empty(), email, firstName, lastName, registeredAt);
    }

    /**
     * Id of the user, requiring it to be assigned.
     *
     * @throws IllegalStateException if the user has not been persisted yet
     */
    public UserId requireId() {
        return id.orElseThrow(
                () -> new IllegalStateException("User %s does not have an id assigned yet".formatted(email)));
    }

    public String fullName() {
        return firstName + " " + lastName;
    }

    private static String requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new InvalidUserException("The user %s is required".formatted(field));
        }
        return value.trim();
    }
}
