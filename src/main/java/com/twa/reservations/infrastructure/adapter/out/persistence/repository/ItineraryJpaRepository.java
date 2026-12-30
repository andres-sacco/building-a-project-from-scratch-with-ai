package com.twa.reservations.infrastructure.adapter.out.persistence.repository;

import com.twa.reservations.infrastructure.adapter.out.persistence.entity.ItineraryJpaEntity;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * Access to the {@code itinerary} table.
 *
 * <p>There is no lookup by content: the data model gives the itinerary no
 * natural key, precisely because the same combination of legs can be sold at
 * a different price. Each new reservation creates its own itinerary, even if
 * it reuses the segments.
 */
public interface ItineraryJpaRepository extends JpaRepository<ItineraryJpaEntity, Long> {}
