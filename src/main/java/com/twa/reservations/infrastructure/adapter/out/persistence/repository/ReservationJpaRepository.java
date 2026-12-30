package com.twa.reservations.infrastructure.adapter.out.persistence.repository;

import com.twa.reservations.infrastructure.adapter.out.persistence.entity.ReservationJpaEntity;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * Access to the {@code reservation} table.
 *
 * <p>The queries use an {@code @EntityGraph} to fetch user, itinerary,
 * segments and passengers in the same query. Without it, rebuilding the
 * aggregate would trigger the classic N+1: one query for the reservation and
 * several more for each collection, on every read.
 *
 * <p>Both collections are ordered ({@code @OrderColumn}) or a {@code Set}, not
 * <em>bags</em>, so Hibernate allows fetching them together.
 */
public interface ReservationJpaRepository extends JpaRepository<ReservationJpaEntity, Long> {

    @Override
    @EntityGraph(attributePaths = {"user", "itinerary", "itinerary.segments", "passengers"})
    Optional<ReservationJpaEntity> findById(Long id);

    /**
     * The lookup by idempotency key is always scoped to the user: the key alone
     * identified the reservation of anyone who had used it, and the key travels
     * in a header that ends up in proxy logs.
     */
    @EntityGraph(attributePaths = {"user", "itinerary", "itinerary.segments", "passengers"})
    Optional<ReservationJpaEntity> findByUserIdAndIdempotencyKey(Long userId, UUID idempotencyKey);

    /**
     * Reads the full aggregates of an already paginated page.
     *
     * <p>It takes no ordering or {@code Pageable}: {@code ReservationSearchJpaQuery}
     * already resolved the page and its order over the ids. Here those
     * reservations are only hydrated, and the adapter restores the order
     * following the list of ids. Doing it the other way around (paginating with
     * the collections already fetched) would force Hibernate to paginate in
     * memory.
     */
    @EntityGraph(attributePaths = {"user", "itinerary", "itinerary.segments", "passengers"})
    List<ReservationJpaEntity> findAllByIdIn(Collection<Long> ids);
}
