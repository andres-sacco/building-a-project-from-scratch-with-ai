package com.twa.reservations.infrastructure.adapter.out.persistence.mapper;

import com.twa.reservations.domain.model.Email;
import com.twa.reservations.domain.model.User;
import com.twa.reservations.domain.model.UserId;
import com.twa.reservations.infrastructure.adapter.out.persistence.entity.UserJpaEntity;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * Translates users between the domain and JPA.
 *
 * <p>There are no use cases on the user yet (the reservation only references
 * it by id), so this mapper exists to complete the mapping to the data model
 * and so that user registration has something to build on when it arrives.
 */
@Component
public class UserMapper {

    public User toDomain(UserJpaEntity entity) {
        return new User(
                Optional.of(UserId.of(entity.getId())),
                Email.of(entity.getEmail()),
                entity.getFirstName(),
                entity.getLastName(),
                entity.getRegisteredAt());
    }

    /** Creates the entity for a new user; the database assigns the id. */
    public UserJpaEntity toNewEntity(User user) {
        return new UserJpaEntity(null, user.email().value(), user.firstName(), user.lastName(), user.registeredAt());
    }
}
