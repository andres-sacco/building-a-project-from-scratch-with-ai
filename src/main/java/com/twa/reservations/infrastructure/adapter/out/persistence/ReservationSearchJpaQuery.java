package com.twa.reservations.infrastructure.adapter.out.persistence;

import com.twa.reservations.application.query.ReservationSearchCriteria;
import com.twa.reservations.application.query.ReservationSortBy;
import com.twa.reservations.application.query.SortDirection;
import com.twa.reservations.domain.model.ReservationStatus;
import com.twa.reservations.infrastructure.adapter.out.persistence.entity.ItineraryJpaEntity;
import com.twa.reservations.infrastructure.adapter.out.persistence.entity.ReservationJpaEntity;
import com.twa.reservations.infrastructure.adapter.out.persistence.entity.ReservationStatusJpa;
import com.twa.reservations.infrastructure.adapter.out.persistence.entity.SegmentJpaEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.CriteriaQuery;
import jakarta.persistence.criteria.Join;
import jakarta.persistence.criteria.ListJoin;
import jakarta.persistence.criteria.Order;
import jakarta.persistence.criteria.Path;
import jakarta.persistence.criteria.Predicate;
import jakarta.persistence.criteria.Root;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/**
 * Resolves the "find ids" part of the reservation listing.
 *
 * <p>It is separate from the adapter because it solves a different problem: the
 * adapter translates between domain and JPA, and this builds a dynamic query.
 *
 * <h2>Why two queries</h2>
 * The aggregate is read with {@code @EntityGraph} to fetch itinerary, segments
 * and passengers without falling into an N+1. But paginating <em>and</em>
 * fetching collections in the same query is not possible: the SQL returns
 * several rows per reservation, so {@code LIMIT} would cut by rows and not by
 * reservations. Hibernate solves it by fetching everything and paginating in
 * memory (with the {@code HHH90003004} warning), which is exactly what you do
 * not want in a listing.
 *
 * <p>That is why paging happens here over the ids, without collections (one row
 * per reservation, a real {@code LIMIT} in the database), and then the full
 * aggregates of that page are read.
 *
 * <h2>Stable order</h2>
 * Every ordering ends with a tie-breaker on id. Without a tie-breaker, two
 * reservations with the same {@code createdAt} can come out in a different
 * order in two queries, and then page 2 repeats or skips rows that page 1
 * already showed.
 *
 * <h2>The first leg</h2>
 * Filtering and sorting by departure date means the departure of the
 * <em>first</em> leg. The order of the legs is the {@code leg_order} column of
 * {@code itinerary_segment}, which in the mapping is the list's
 * {@code @OrderColumn}: {@code index(segment) = 0} is the first leg, and the
 * join does not multiply rows because there is exactly one per itinerary.
 */
@Component
public class ReservationSearchJpaQuery implements ReservationSearchQuery {

    private static final int FIRST_SEGMENT_INDEX = 0;

    @PersistenceContext
    private EntityManager entityManager;

    @Override
    public long count(ReservationSearchCriteria criteria) {
        CriteriaBuilder builder = entityManager.getCriteriaBuilder();
        CriteriaQuery<Long> query = builder.createQuery(Long.class);
        Root<ReservationJpaEntity> reservation = query.from(ReservationJpaEntity.class);
        ListJoin<ItineraryJpaEntity, SegmentJpaEntity> firstSegment = joinFirstSegment(reservation);

        query.select(builder.count(reservation.get("id")))
                .where(toPredicates(builder, reservation, firstSegment, criteria));

        return entityManager.createQuery(query).getSingleResult();
    }

    @Override
    public List<Long> findPageOfIds(ReservationSearchCriteria criteria) {
        CriteriaBuilder builder = entityManager.getCriteriaBuilder();
        CriteriaQuery<Long> query = builder.createQuery(Long.class);
        Root<ReservationJpaEntity> reservation = query.from(ReservationJpaEntity.class);
        ListJoin<ItineraryJpaEntity, SegmentJpaEntity> firstSegment = joinFirstSegment(reservation);

        query.select(reservation.get("id"))
                .where(toPredicates(builder, reservation, firstSegment, criteria))
                .orderBy(toOrder(builder, reservation, firstSegment, criteria));

        return entityManager
                .createQuery(query)
                .setFirstResult(criteria.offset())
                .setMaxResults(criteria.size())
                .getResultList();
    }

    private static ListJoin<ItineraryJpaEntity, SegmentJpaEntity> joinFirstSegment(
            Root<ReservationJpaEntity> reservation) {
        Join<ReservationJpaEntity, ItineraryJpaEntity> itinerary = reservation.join("itinerary");
        return itinerary.joinList("segments");
    }

    private static Predicate[] toPredicates(
            CriteriaBuilder builder,
            Root<ReservationJpaEntity> reservation,
            ListJoin<ItineraryJpaEntity, SegmentJpaEntity> firstSegment,
            ReservationSearchCriteria criteria) {
        List<Predicate> predicates = new ArrayList<>();
        predicates.add(builder.equal(firstSegment.index(), FIRST_SEGMENT_INDEX));

        // The filter arrives as an email (what the client knows) and is resolved
        // with a join against app_user, not with the internal id.
        criteria.userEmail()
                .ifPresent(email ->
                        predicates.add(builder.equal(reservation.join("user").get("email"), email.value())));

        if (criteria.filtersByStatus()) {
            predicates.add(reservation.get("status").in(toJpaStatuses(criteria.statuses())));
        }

        Path<Instant> departureAt = firstSegment.get("departureAt");
        criteria.departureFrom().ifPresent(from -> predicates.add(builder.greaterThanOrEqualTo(departureAt, from)));
        criteria.departureTo().ifPresent(to -> predicates.add(builder.lessThanOrEqualTo(departureAt, to)));

        return predicates.toArray(Predicate[]::new);
    }

    private static List<Order> toOrder(
            CriteriaBuilder builder,
            Root<ReservationJpaEntity> reservation,
            ListJoin<ItineraryJpaEntity, SegmentJpaEntity> firstSegment,
            ReservationSearchCriteria criteria) {
        Path<?> sortPath = criteria.sortBy() == ReservationSortBy.FIRST_DEPARTURE_AT
                ? firstSegment.get("departureAt")
                : reservation.get("createdAt");
        Path<?> tieBreaker = reservation.get("id");

        boolean ascending = criteria.direction() == SortDirection.ASC;
        return ascending
                ? List.of(builder.asc(sortPath), builder.asc(tieBreaker))
                : List.of(builder.desc(sortPath), builder.desc(tieBreaker));
    }

    private static Set<ReservationStatusJpa> toJpaStatuses(Set<ReservationStatus> statuses) {
        return statuses.stream().map(ReservationStatusJpa::fromDomain).collect(Collectors.toSet());
    }
}
