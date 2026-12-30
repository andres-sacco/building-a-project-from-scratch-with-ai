package com.twa.reservations.infrastructure.adapter.out.persistence.mapper;

import com.twa.reservations.domain.model.Passenger;
import com.twa.reservations.domain.model.PassengerId;
import com.twa.reservations.infrastructure.adapter.out.persistence.entity.PassengerJpaEntity;
import java.util.Optional;
import org.springframework.stereotype.Component;

/** Translates passengers between the domain and JPA. */
@Component
public class PassengerMapper {

    public Passenger toDomain(PassengerJpaEntity entity) {
        return new Passenger(
                Optional.of(PassengerId.of(entity.getId())),
                entity.getFirstName(),
                entity.getLastName(),
                entity.getBirthDate(),
                Optional.ofNullable(entity.getDocumentNumber()));
    }

    /** Creates the entity for a new passenger; the database assigns the id. */
    public PassengerJpaEntity toNewEntity(Passenger passenger) {
        return new PassengerJpaEntity(
                null,
                passenger.firstName(),
                passenger.lastName(),
                passenger.birthDate(),
                passenger.documentNumber().orElse(null));
    }
}
