package com.twa.reservations.application.exception;

import com.twa.reservations.domain.model.UserId;

/**
 * The user who owns the reservation does not exist.
 *
 * <p>It is not validated with a prior {@code SELECT}: the foreign key of the
 * data model does the work and the error is translated. Besides being one
 * query fewer, it avoids the "I check, it exists, and in between someone
 * deletes it" race.
 */
public class UnknownUserException extends ApplicationException {

    private final UserId userId;

    public UnknownUserException(UserId userId, Throwable cause) {
        super("User %s does not exist".formatted(userId), cause);
        this.userId = userId;
    }

    public UserId userId() {
        return userId;
    }
}
