package com.twa.reservations.infrastructure.adapter.out.persistence.mapper;

import com.twa.reservations.domain.model.Itinerary;
import com.twa.reservations.domain.model.ItineraryId;
import com.twa.reservations.domain.model.Money;
import com.twa.reservations.domain.model.Segment;
import com.twa.reservations.infrastructure.adapter.out.persistence.entity.ItineraryJpaEntity;
import com.twa.reservations.infrastructure.adapter.out.persistence.entity.SegmentJpaEntity;
import java.util.List;
import java.util.Objects;
import org.springframework.stereotype.Component;

/** Translates itineraries between the domain and JPA. */
@Component
public class ItineraryMapper {

    private final SegmentMapper segmentMapper;

    public ItineraryMapper(SegmentMapper segmentMapper) {
        this.segmentMapper = Objects.requireNonNull(segmentMapper);
    }

    public Itinerary toDomain(ItineraryJpaEntity entity) {
        List<Segment> segments =
                entity.getSegments().stream().map(segmentMapper::toDomain).toList();

        return Itinerary.existing(
                ItineraryId.of(entity.getId()), new Money(entity.getPrice(), entity.getCurrency()), segments);
    }

    /**
     * Creates the entity for a new itinerary, with the segments already
     * resolved by the adapter (some will be existing rows and others new ones).
     *
     * <p>The order of the list is what ends up in the {@code leg_order} column of
     * the join table, so it is preserved as is.
     */
    public ItineraryJpaEntity toNewEntity(Itinerary itinerary, List<SegmentJpaEntity> resolvedSegments) {
        Money price = itinerary.price();
        return new ItineraryJpaEntity(null, price.amount(), price.currency(), resolvedSegments);
    }
}
