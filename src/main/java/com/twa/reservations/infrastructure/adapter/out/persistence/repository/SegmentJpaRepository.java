package com.twa.reservations.infrastructure.adapter.out.persistence.repository;

import com.twa.reservations.infrastructure.adapter.out.persistence.entity.SegmentJpaEntity;
import java.time.Instant;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * Access to the {@code segment} table.
 *
 * <p>The lookup by natural key is what allows reusing the leg instead of
 * duplicating it: it matches exactly the {@code UNIQUE (origin, destination,
 * airline, flight_date)} of the data model, which is also the index that
 * serves it.
 */
public interface SegmentJpaRepository extends JpaRepository<SegmentJpaEntity, Long> {

    Optional<SegmentJpaEntity> findByOriginAndDestinationAndAirlineAndDepartureAt(
            String origin, String destination, String airline, Instant departureAt);

    /**
     * Inserts the segment only if it does not exist, delegating the decision to
     * the table's {@code UNIQUE}.
     *
     * <p>It is an {@code INSERT ... ON CONFLICT DO NOTHING} and not a
     * "query, and insert if missing" because the latter has a race: two
     * concurrent transactions with the same leg would both see it does not exist
     * and both would try to insert it. The second one would get a constraint
     * violation, and with JPA that marks the whole transaction as
     * <em>rollback-only</em>: it could no longer retry or go on with the
     * reservation. {@code DO NOTHING} avoids the error: if another transaction is
     * inserting the same row, it waits for it to finish and does nothing.
     *
     * <p>The date is passed as an {@link Instant}, the same type the entity
     * maps, so that the native query and Hibernate write exactly the same value
     * into the {@code TIMESTAMP} column without time zone. Passing a
     * {@code LocalDateTime} does not work: {@code hibernate.jdbc.time_zone} is
     * applied to it too and the value is shifted by the server offset, so the
     * lookup by natural key would not find the row just inserted.
     *
     * @return 1 if it inserted, 0 if it already existed
     */
    @Modifying(flushAutomatically = true)
    @Query(value = """
            INSERT INTO segment (origin, destination, airline, flight_date)
            VALUES (:origin, :destination, :airline, :departureAt)
            ON CONFLICT ON CONSTRAINT uq_segment DO NOTHING
            """, nativeQuery = true)
    int insertIfAbsent(
            @Param("origin") String origin,
            @Param("destination") String destination,
            @Param("airline") String airline,
            @Param("departureAt") Instant departureAt);
}
