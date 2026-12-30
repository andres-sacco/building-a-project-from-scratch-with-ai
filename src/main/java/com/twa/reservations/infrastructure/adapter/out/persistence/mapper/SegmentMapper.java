package com.twa.reservations.infrastructure.adapter.out.persistence.mapper;

import com.twa.reservations.domain.model.AirportCode;
import com.twa.reservations.domain.model.Segment;
import com.twa.reservations.domain.model.SegmentId;
import com.twa.reservations.infrastructure.adapter.out.persistence.entity.SegmentJpaEntity;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * Translates segments between the domain and JPA.
 *
 * <p>Mappers exist so that JPA entities never leave this package: they are the
 * only place where the two models know each other. Without them, persistence
 * annotations would end up decorating the business model and we would lose the
 * ability to change one without the other.
 */
@Component
public class SegmentMapper {

    public Segment toDomain(SegmentJpaEntity entity) {
        return new Segment(
                Optional.of(SegmentId.of(entity.getId())),
                AirportCode.of(entity.getOrigin()),
                AirportCode.of(entity.getDestination()),
                entity.getAirline(),
                entity.getDepartureAt());
    }

    /**
     * Creates the entity for a new segment. The database assigns the id, so it
     * is null even if the domain segment already had one: to reuse an existing
     * row the adapter uses the row it fetched from the query, not an entity
     * built here.
     */
    public SegmentJpaEntity toNewEntity(Segment segment) {
        return new SegmentJpaEntity(
                null,
                segment.origin().value(),
                segment.destination().value(),
                segment.airline(),
                segment.departureAt());
    }
}
