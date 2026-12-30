package com.twa.reservations.infrastructure.adapter.out.persistence.repository;

import com.twa.reservations.infrastructure.adapter.out.persistence.entity.UserJpaEntity;
import java.time.Instant;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * Access to the {@code app_user} table.
 *
 * <p>The lookup by email uses the {@code UNIQUE} of the data model and is what
 * prevents duplicating the same person across reservations.
 */
public interface UserJpaRepository extends JpaRepository<UserJpaEntity, Long> {

    Optional<UserJpaEntity> findByEmail(String email);

    /**
     * Inserts the user only if there is no other one with the same email.
     *
     * <p>Same reasoning as in {@code PassengerJpaRepository.insertIfAbsent}:
     * {@code DO NOTHING} resolves the race between two concurrent reservations
     * of the same new user without breaking the transaction. Without it, the
     * second one would get a constraint violation and would lose the whole
     * reservation over a user that, in fact, already exists.
     *
     * @return 1 if it inserted, 0 if it already existed
     */
    @Modifying(flushAutomatically = true)
    @Query(value = """
            INSERT INTO app_user (email, first_name, last_name, created_at)
            VALUES (:email, :firstName, :lastName, :registeredAt)
            ON CONFLICT ON CONSTRAINT uq_app_user_email DO NOTHING
            """, nativeQuery = true)
    int insertIfAbsent(
            @Param("email") String email,
            @Param("firstName") String firstName,
            @Param("lastName") String lastName,
            @Param("registeredAt") Instant registeredAt);
}
