package com.twa.reservations.infrastructure.adapter.out.persistence.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.time.Instant;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * The {@code segment} table.
 *
 * <p>It is shared between itineraries: the natural key
 * {@code (origin, destination, airline, flight_date)} is {@code UNIQUE}, and the
 * adapter reuses the existing row instead of inserting a new one.
 *
 * <p>{@code flight_date} is a {@code TIMESTAMP} without time zone and stores
 * UTC. The JDBC type is forced so it matches the column exactly;
 * {@code hibernate.jdbc.time_zone} guarantees the conversion to UTC.
 */
@Entity
@Table(
        name = "segment",
        uniqueConstraints =
                @UniqueConstraint(
                        name = "uq_segment",
                        columnNames = {"origin", "destination", "airline", "flight_date"}))
public class SegmentJpaEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "origin", nullable = false, length = 3)
    private String origin;

    @Column(name = "destination", nullable = false, length = 3)
    private String destination;

    @Column(name = "airline", nullable = false, length = 50)
    private String airline;

    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    @Column(name = "flight_date", nullable = false)
    private Instant departureAt;

    protected SegmentJpaEntity() {
        // Required by JPA.
    }

    public SegmentJpaEntity(Long id, String origin, String destination, String airline, Instant departureAt) {
        this.id = id;
        this.origin = origin;
        this.destination = destination;
        this.airline = airline;
        this.departureAt = departureAt;
    }

    public Long getId() {
        return id;
    }

    public String getOrigin() {
        return origin;
    }

    public String getDestination() {
        return destination;
    }

    public String getAirline() {
        return airline;
    }

    public Instant getDepartureAt() {
        return departureAt;
    }
}
