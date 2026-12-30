package com.twa.reservations.application.port.out;

import com.twa.reservations.domain.model.Email;
import com.twa.reservations.domain.model.User;
import java.util.Optional;

/** Persistence of the user master data. */
public interface UserRepositoryPort {

    /**
     * Finds the user without registering it.
     *
     * <p>It is needed because the lookup by idempotency key is now scoped to
     * the user, and that lookup happens before the request is validated.
     * Without this method, the registration would have to be moved earlier
     * too, and then any invalid request would leave a row in the master data:
     * the same poisoning through junk registrations that rate limiting tries
     * to keep in check.
     */
    Optional<User> findByEmail(Email email);

    /**
     * Returns the existing user or registers it.
     *
     * <p>It resolves the race between two simultaneous registrations of the
     * same email in the database and not in the application.
     */
    User findOrRegister(User candidate);
}
