package com.twa.reservations.infrastructure.adapter.out.persistence.mapper;

import com.twa.reservations.domain.model.IdempotencyKey;
import com.twa.reservations.domain.model.Passenger;
import com.twa.reservations.domain.model.Reservation;
import com.twa.reservations.domain.model.ReservationId;
import com.twa.reservations.infrastructure.adapter.out.persistence.entity.ItineraryJpaEntity;
import com.twa.reservations.infrastructure.adapter.out.persistence.entity.PassengerJpaEntity;
import com.twa.reservations.infrastructure.adapter.out.persistence.entity.ReservationJpaEntity;
import com.twa.reservations.infrastructure.adapter.out.persistence.entity.ReservationStatusJpa;
import com.twa.reservations.infrastructure.adapter.out.persistence.entity.UserJpaEntity;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Translates the full reservation between the domain and JPA.
 *
 * <p>It is the aggregate mapper: it builds the reservation with its itinerary
 * and its passengers, so it delegates to {@link ItineraryMapper} and
 * {@link PassengerMapper} instead of repeating that translation.
 */
@Component
public class ReservationMapper {

    private final ItineraryMapper itineraryMapper;
    private final PassengerMapper passengerMapper;
    private final UserMapper userMapper;

    public ReservationMapper(ItineraryMapper itineraryMapper, PassengerMapper passengerMapper, UserMapper userMapper) {
        this.itineraryMapper = Objects.requireNonNull(itineraryMapper);
        this.passengerMapper = Objects.requireNonNull(passengerMapper);
        this.userMapper = Objects.requireNonNull(userMapper);
    }

    public Reservation toDomain(ReservationJpaEntity entity) {
        // Passengers come in a Set: they are sorted by id so the aggregate is
        // always rebuilt the same way and the tests do not depend on the order
        // in which the database returns the rows.
        List<Passenger> passengers = entity.getPassengers().stream()
                .sorted(Comparator.comparing(PassengerJpaEntity::getId))
                .map(passengerMapper::toDomain)
                .toList();

        return Reservation.rehydrate(
                ReservationId.of(entity.getId()),
                userMapper.toDomain(entity.getUser()),
                IdempotencyKey.of(entity.getIdempotencyKey()),
                itineraryMapper.toDomain(entity.getItinerary()),
                passengers,
                entity.getStatus().toDomain(),
                entity.getCreatedAt(),
                entity.getUpdatedAt(),
                entity.getVersion());
    }

    /**
     * Creates the entity for a new reservation, with the itinerary and the
     * passengers already resolved and persisted by the adapter.
     *
     * <p>Neither the id nor the version is assigned here: they belong to the
     * database ({@code BIGSERIAL} and {@code @Version}).
     */
    public ReservationJpaEntity toNewEntity(
            Reservation reservation,
            UserJpaEntity user,
            ItineraryJpaEntity itinerary,
            List<PassengerJpaEntity> passengers) {
        Set<PassengerJpaEntity> uniquePassengers = new LinkedHashSet<>(passengers);
        return new ReservationJpaEntity(
                user,
                itinerary,
                ReservationStatusJpa.fromDomain(reservation.status()),
                reservation.createdAt(),
                reservation.updatedAt(),
                reservation.idempotencyKey().value(),
                uniquePassengers);
    }
}
