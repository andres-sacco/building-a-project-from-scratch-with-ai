package com.twa.reservations.infrastructure.adapter.out.persistence;

import com.twa.reservations.application.port.out.UserRepositoryPort;
import com.twa.reservations.domain.model.Email;
import com.twa.reservations.domain.model.User;
import com.twa.reservations.infrastructure.adapter.out.persistence.mapper.UserMapper;
import com.twa.reservations.infrastructure.adapter.out.persistence.repository.UserJpaRepository;
import com.twa.reservations.infrastructure.logging.PiiMasker;
import java.util.Objects;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Repository;

/**
 * Outbound adapter that implements {@link UserRepositoryPort} on top of
 * PostgreSQL.
 *
 * <h2>Row reuse</h2>
 * As with segments and passengers, before inserting it tries to reuse the
 * existing row using the natural key of the data model: the {@code UNIQUE} on
 * {@code app_user.email}. Someone who books again is the same user, not a new
 * one.
 *
 * <p>If the user already exists, it is returned exactly as stored: the
 * reservation <em>identifies</em> the user, it does not update their profile.
 * Overwriting the name with the one from the latest request would turn a
 * reservation into a covert edit of the user, and any client could rename
 * someone else just by knowing their email.
 *
 * <h2>Concurrency</h2>
 * Between the lookup and the insert there is a window in which another
 * transaction can create the same user. The {@code INSERT ... ON CONFLICT DO
 * NOTHING} closes it: the loser does not fail, and the following query finds
 * the other transaction's row.
 */
@Repository
public class UserPersistenceAdapter implements UserRepositoryPort {

    private static final Logger log = LoggerFactory.getLogger(UserPersistenceAdapter.class);

    private final UserJpaRepository userRepository;
    private final UserMapper userMapper;

    public UserPersistenceAdapter(UserJpaRepository userRepository, UserMapper userMapper) {
        this.userRepository = Objects.requireNonNull(userRepository);
        this.userMapper = Objects.requireNonNull(userMapper);
    }

    @Override
    public Optional<User> findByEmail(Email email) {
        Objects.requireNonNull(email, "Email is required");
        return userRepository.findByEmail(email.value()).map(userMapper::toDomain);
    }

    @Override
    public User findOrRegister(User candidate) {
        Objects.requireNonNull(candidate, "User is required");

        String email = candidate.email().value();
        return userRepository.findByEmail(email).map(userMapper::toDomain).orElseGet(() -> register(candidate, email));
    }

    private User register(User candidate, String email) {
        int inserted = userRepository.insertIfAbsent(
                email, candidate.firstName(), candidate.lastName(), candidate.registeredAt());

        // The email is masked in both cases: these logs leave the perimeter
        // for the observability SaaS, which has no reason to inherit regulated
        // personal data. And registration goes down to DEBUG: in production it
        // is noise, and the data that matters (how many users register) is
        // already in the metrics.
        if (inserted == 0) {
            log.debug("Another transaction registered user {} first; reusing its row", PiiMasker.mask(email));
        } else {
            log.debug("User registered while booking: {}", PiiMasker.mask(email));
        }

        return userRepository
                .findByEmail(email)
                .map(userMapper::toDomain)
                // Masked, like the two lines above. Without this the email
                // leaked in plain text through the unhandled exception path,
                // which also logs it with a stack trace at ERROR level: the
                // same file stated the rule six lines earlier and broke it
                // here (finding 2).
                .orElseThrow(() -> new IllegalStateException(
                        "User %s was not available after the insert".formatted(PiiMasker.mask(email))));
    }
}
