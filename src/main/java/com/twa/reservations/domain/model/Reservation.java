package com.twa.reservations.domain.model;

import com.twa.reservations.domain.exception.InvalidReservationException;
import com.twa.reservations.domain.exception.ItineraryAlreadyDepartedException;
import com.twa.reservations.domain.exception.ReservationAlreadyCancelledException;
import com.twa.reservations.domain.exception.ReservationNotModifiableException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Aggregate root: the reservation.
 *
 * <p>It belongs to a {@link User}, points to an {@link Itinerary}, and carries
 * one or more {@link Passenger}. It concentrates the rules for creation,
 * confirmation, modification, and cancellation. It knows nothing about
 * persistence, HTTP, or Spring: only {@code java.*} and domain types.
 *
 * <h2>Identity</h2>
 * The {@link ReservationId} is assigned by the database, so it is empty until
 * the reservation is persisted. The identity of the aggregate is the
 * {@link IdempotencyKey}, which exists from the very beginning and is unique in
 * the data model: that is why {@code equals} and {@code hashCode} use it.
 *
 * <h2>Immutability</h2>
 * Every operation returns a new instance instead of mutating the current one.
 * With many concurrent users this removes a whole class of errors: a shared
 * instance cannot be left in an intermediate state while another thread reads
 * it.
 *
 * <h2>Concurrency control</h2>
 * {@link #version()} is the version the aggregate was read with. The domain
 * does not increment it: the persistence adapter does it via {@code @Version},
 * and rejects the write if another process modified the reservation in the
 * meantime.
 *
 * <h2>Events</h2>
 * Domain events are not accumulated here: they are built from the already
 * saved reservation (see {@code domain.event}), because until then the
 * {@link ReservationId} that the consumer needs does not exist.
 */
public final class Reservation {

    private final Optional<ReservationId> id;
    private final User user;
    private final IdempotencyKey idempotencyKey;
    private final Itinerary itinerary;
    private final List<Passenger> passengers;
    private final ReservationStatus status;
    private final Instant createdAt;
    private final Instant updatedAt;
    private final long version;

    private Reservation(
            Optional<ReservationId> id,
            User user,
            IdempotencyKey idempotencyKey,
            Itinerary itinerary,
            List<Passenger> passengers,
            ReservationStatus status,
            Instant createdAt,
            Instant updatedAt,
            long version) {
        this.id = Objects.requireNonNull(id, "The id is required (use Optional.empty() if not assigned)");
        this.user = Objects.requireNonNull(user, "The user is required");
        if (user.id().isEmpty()) {
            // A reservation is attributed to a user who already exists: the
            // foreign key in the data model allows nothing else. Checking it
            // here keeps the error from showing up only at persistence time.
            throw new InvalidReservationException(
                    "Cannot attribute a reservation to user %s: the user is not registered yet"
                            .formatted(user.email()));
        }
        this.idempotencyKey = Objects.requireNonNull(idempotencyKey, "The idempotency key is required");
        this.itinerary = Objects.requireNonNull(itinerary, "The itinerary is required");
        this.status = Objects.requireNonNull(status, "The status is required");
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt is required");
        this.updatedAt = Objects.requireNonNull(updatedAt, "updatedAt is required");
        Objects.requireNonNull(passengers, "The passengers are required");
        if (version < 0) {
            throw new IllegalArgumentException("The version cannot be negative");
        }
        this.passengers = List.copyOf(passengers);
        this.version = version;
    }

    /**
     * Creates a new reservation, in {@link ReservationStatus#PENDING} status.
     *
     * @param now current instant, injected by the use case from a
     *            {@link java.time.Clock}, so that time-based rules can be
     *            verified in tests
     * @throws InvalidReservationException        if there are no passengers, if there are duplicates,
     *                                            or if any of them has a future birth date
     * @throws ItineraryAlreadyDepartedException if the itinerary has already started
     */
    public static Reservation create(
            User user, IdempotencyKey idempotencyKey, Itinerary itinerary, List<Passenger> passengers, Instant now) {
        Objects.requireNonNull(itinerary, "The itinerary is required");
        Objects.requireNonNull(passengers, "The passengers are required");
        Objects.requireNonNull(now, "The current instant is required");

        validatePassengers(passengers, now);
        if (itinerary.hasDeparted(now)) {
            throw new ItineraryAlreadyDepartedException(
                    "Cannot book itinerary %s-%s: the first leg has already departed (%s)"
                            .formatted(itinerary.origin(), itinerary.destination(), itinerary.firstDeparture()));
        }

        return new Reservation(
                Optional.empty(), user, idempotencyKey, itinerary, passengers, ReservationStatus.PENDING, now, now, 0L);
    }

    /**
     * Rebuilds an existing reservation from its persisted state. It is the
     * only path outbound adapters must use: it does not trigger the creation
     * rules, so it can read historical reservations whose flight has already
     * passed.
     */
    public static Reservation rehydrate(
            ReservationId id,
            User user,
            IdempotencyKey idempotencyKey,
            Itinerary itinerary,
            List<Passenger> passengers,
            ReservationStatus status,
            Instant createdAt,
            Instant updatedAt,
            long version) {
        Objects.requireNonNull(id, "The id is required when rebuilding a reservation");
        if (passengers.isEmpty()) {
            throw new InvalidReservationException("Reservation %s has no passengers".formatted(id));
        }
        return new Reservation(
                Optional.of(id), user, idempotencyKey, itinerary, passengers, status, createdAt, updatedAt, version);
    }

    /**
     * Confirms the reservation.
     *
     * @throws ReservationNotModifiableException  if it is not pending
     * @throws ItineraryAlreadyDepartedException if the itinerary has already started
     */
    public Reservation confirm(Instant now) {
        Objects.requireNonNull(now, "The current instant is required");

        if (status != ReservationStatus.PENDING) {
            throw new ReservationNotModifiableException(describeId(), status);
        }
        requireNotDeparted(now, "confirm");

        return copyWith(itinerary, ReservationStatus.CONFIRMED, now);
    }

    /**
     * Changes the itinerary of the reservation.
     *
     * @throws ReservationNotModifiableException  if the reservation is cancelled
     * @throws ItineraryAlreadyDepartedException if the current itinerary has already started
     *                                            or if the new one has already started
     */
    public Reservation changeItinerary(Itinerary newItinerary, Instant now) {
        Objects.requireNonNull(newItinerary, "The new itinerary is required");
        Objects.requireNonNull(now, "The current instant is required");

        if (!status.isActive()) {
            throw new ReservationNotModifiableException(describeId(), status);
        }
        requireNotDeparted(now, "modify");
        if (newItinerary.hasDeparted(now)) {
            throw new ItineraryAlreadyDepartedException(
                    "Cannot book itinerary %s-%s: the first leg has already departed (%s)"
                            .formatted(
                                    newItinerary.origin(), newItinerary.destination(), newItinerary.firstDeparture()));
        }

        return copyWith(newItinerary, status, now);
    }

    /**
     * Cancels the reservation. It is a soft delete: the record is kept.
     *
     * @throws ReservationAlreadyCancelledException if it was already cancelled
     * @throws ItineraryAlreadyDepartedException   if the itinerary has already started
     */
    public Reservation cancel(Instant now) {
        Objects.requireNonNull(now, "The current instant is required");

        if (status == ReservationStatus.CANCELLED) {
            throw new ReservationAlreadyCancelledException(describeId());
        }
        requireNotDeparted(now, "cancel");

        return copyWith(itinerary, ReservationStatus.CANCELLED, now);
    }

    /**
     * Returns a copy with the given id. The persistence adapter uses it to
     * reflect the id that the database assigned on insert.
     */
    public Reservation withId(ReservationId assignedId) {
        Objects.requireNonNull(assignedId, "The assigned id is required");
        return new Reservation(
                Optional.of(assignedId),
                user,
                idempotencyKey,
                itinerary,
                passengers,
                status,
                createdAt,
                updatedAt,
                version);
    }

    /** Returns a copy with the given version, as it was stored. */
    public Reservation withVersion(long newVersion) {
        return new Reservation(
                id, user, idempotencyKey, itinerary, passengers, status, createdAt, updatedAt, newVersion);
    }

    /**
     * Returns a copy with the given passengers. The persistence adapter uses it
     * to replace the new passengers with the already persisted ones (with their
     * assigned id), without going through the creation rules again.
     */
    public Reservation withPassengers(List<Passenger> resolvedPassengers) {
        Objects.requireNonNull(resolvedPassengers, "The passengers are required");
        if (resolvedPassengers.size() != passengers.size()) {
            throw new IllegalArgumentException(
                    "The list of resolved passengers must have the same size as the original");
        }
        return new Reservation(
                id, user, idempotencyKey, itinerary, resolvedPassengers, status, createdAt, updatedAt, version);
    }

    /** Returns a copy with the given itinerary, already persisted and with its id. */
    public Reservation withItinerary(Itinerary persistedItinerary) {
        Objects.requireNonNull(persistedItinerary, "The itinerary is required");
        return new Reservation(
                id, user, idempotencyKey, persistedItinerary, passengers, status, createdAt, updatedAt, version);
    }

    public Optional<ReservationId> id() {
        return id;
    }

    /**
     * Id of the reservation, requiring it to be assigned.
     *
     * @throws IllegalStateException if the reservation has not been persisted yet
     */
    public ReservationId requireId() {
        return id.orElseThrow(() ->
                new IllegalStateException("Reservation %s does not have an id assigned yet".formatted(idempotencyKey)));
    }

    /**
     * Owner of the reservation.
     *
     * <p>The user is stored and not just its id because both sides are needed:
     * domain events identify the recipient by {@link UserId} (so that an email
     * change does not force them to be re-emitted) and the API exposes it by
     * {@link Email}, which is what the client knows. A single field would force
     * resolving the other half on every read.
     */
    public User user() {
        return user;
    }

    /** Id of the reservation owner. */
    public UserId userId() {
        return user.requireId();
    }

    public IdempotencyKey idempotencyKey() {
        return idempotencyKey;
    }

    public Itinerary itinerary() {
        return itinerary;
    }

    public List<Passenger> passengers() {
        return passengers;
    }

    public ReservationStatus status() {
        return status;
    }

    public Instant createdAt() {
        return createdAt;
    }

    public Instant updatedAt() {
        return updatedAt;
    }

    public long version() {
        return version;
    }

    private Reservation copyWith(Itinerary newItinerary, ReservationStatus newStatus, Instant now) {
        return new Reservation(id, user, idempotencyKey, newItinerary, passengers, newStatus, createdAt, now, version);
    }

    private void requireNotDeparted(Instant now, String operation) {
        if (itinerary.hasDeparted(now)) {
            throw new ItineraryAlreadyDepartedException("Cannot %s reservation %s: the itinerary already started at %s"
                    .formatted(operation, describeId(), itinerary.firstDeparture()));
        }
    }

    /** Readable reference of the reservation, whether or not the id is usable (it may not be assigned). */
    private String describeId() {
        return id.map(ReservationId::toString).orElseGet(idempotencyKey::toString);
    }

    private static void validatePassengers(List<Passenger> passengers, Instant now) {
        if (passengers.isEmpty()) {
            throw new InvalidReservationException("The reservation must have at least one passenger");
        }

        // The messages point to the POSITION of the passenger in the list and
        // not to their name. The full name and the birth date are personal
        // data, and a domain exception message travels to the error body and,
        // one `log.warn` away, to the logging SaaS. The position is enough for
        // the client to know which field to flag, which is the only thing the
        // message has to achieve.
        Set<String> identities = new HashSet<>();
        for (int index = 0; index < passengers.size(); index++) {
            Passenger passenger = passengers.get(index);
            if (!identities.add(passenger.identityKey())) {
                throw new InvalidReservationException(
                        "The passenger at position %d appears more than once in the reservation".formatted(index + 1));
            }
            if (passenger.isBornAfter(now.atZone(ZoneOffset.UTC).toLocalDate())) {
                throw new InvalidReservationException(
                        "The birth date of the passenger at position %d is in the future".formatted(index + 1));
            }
        }
    }

    /**
     * Identity by idempotency key: it is unique in the data model and exists
     * before persisting, unlike the id.
     */
    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        return other instanceof Reservation that && idempotencyKey.equals(that.idempotencyKey);
    }

    @Override
    public int hashCode() {
        return idempotencyKey.hashCode();
    }

    /**
     * Without the user's email.
     *
     * <p>A {@code toString()} is what ends up inside an exception message or a
     * log argument without anyone explicitly deciding it, and this one used to
     * write email, route, and date on the same line (that is, the trip of an
     * identified person). What remains identifies the reservation without
     * identifying anyone: the user's internal id resolves the identity with a
     * {@code SELECT} against our database, which is exactly the property we
     * want.
     */
    @Override
    public String toString() {
        return "Reservation[id=%s, userId=%s, status=%s, itinerary=%s-%s, passengers=%d, version=%d]"
                .formatted(
                        describeId(),
                        user.id().map(Object::toString).orElse("<new>"),
                        status,
                        itinerary.origin(),
                        itinerary.destination(),
                        passengers.size(),
                        version);
    }
}
