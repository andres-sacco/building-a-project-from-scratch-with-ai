package com.twa.reservations.infrastructure.adapter.out.persistence.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.JoinTable;
import jakarta.persistence.ManyToMany;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * The {@code reservation} table.
 *
 * <h2>Concurrency</h2>
 * {@code @Version} on the {@code version} column enables JPA optimistic locking:
 * when two transactions read the same reservation and want to write it, only
 * one wins; the other gets {@code OptimisticLockingFailureException}, which the
 * adapter translates into {@code ConcurrentUpdateException}.
 *
 * <p>{@code idempotency_key} is {@code UNIQUE}: it is what prevents a client
 * retry (or two concurrent requests with the same key) from creating two
 * reservations. The database gives the guarantee, not the application.
 *
 * <h2>Relationships</h2>
 * The user is a {@code @ManyToOne} and is fetched together with the
 * reservation. It used to be a plain column, on the grounds that the id was
 * enough for the reservation; it stopped being enough when the API started
 * identifying the user by email, which is the data the client knows. The join
 * is paid once per read and avoids one query per reservation to resolve the
 * same data.
 */
@Entity
@Table(name = "reservation")
public class ReservationJpaEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private UserJpaEntity user;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "itinerary_id", nullable = false)
    private ItineraryJpaEntity itinerary;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private ReservationStatusJpa status;

    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @JdbcTypeCode(SqlTypes.TIMESTAMP)
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Version
    @Column(name = "version", nullable = false)
    private Integer version;

    @Column(name = "idempotency_key", nullable = false, unique = true, updatable = false)
    private UUID idempotencyKey;

    @ManyToMany(fetch = FetchType.LAZY)
    @JoinTable(
            name = "reservation_passenger",
            joinColumns = @JoinColumn(name = "reservation_id"),
            inverseJoinColumns = @JoinColumn(name = "passenger_id"))
    private Set<PassengerJpaEntity> passengers = new LinkedHashSet<>();

    protected ReservationJpaEntity() {
        // Required by JPA.
    }

    public ReservationJpaEntity(
            UserJpaEntity user,
            ItineraryJpaEntity itinerary,
            ReservationStatusJpa status,
            Instant createdAt,
            Instant updatedAt,
            UUID idempotencyKey,
            Set<PassengerJpaEntity> passengers) {
        this.user = user;
        this.itinerary = itinerary;
        this.status = status;
        this.createdAt = createdAt;
        this.updatedAt = updatedAt;
        this.idempotencyKey = idempotencyKey;
        this.passengers = new LinkedHashSet<>(passengers);
    }

    public Long getId() {
        return id;
    }

    public UserJpaEntity getUser() {
        return user;
    }

    public ItineraryJpaEntity getItinerary() {
        return itinerary;
    }

    public ReservationStatusJpa getStatus() {
        return status;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public Integer getVersion() {
        return version;
    }

    public UUID getIdempotencyKey() {
        return idempotencyKey;
    }

    public Set<PassengerJpaEntity> getPassengers() {
        return passengers;
    }

    /**
     * Applies the changes a reservation update allows.
     *
     * <p>Only status, itinerary and update date: the user, the creation date,
     * the idempotency key and the passengers do not change in the operations
     * that exist today, and the columns are marked {@code updatable = false}
     * where appropriate to make that explicit.
     */
    public void apply(ReservationStatusJpa newStatus, ItineraryJpaEntity newItinerary, Instant newUpdatedAt) {
        this.status = newStatus;
        this.itinerary = newItinerary;
        this.updatedAt = newUpdatedAt;
    }
}
