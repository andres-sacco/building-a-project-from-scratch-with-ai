package com.twa.reservations.infrastructure.adapter.out.persistence;

import com.twa.reservations.application.exception.ConcurrentUpdateException;
import com.twa.reservations.application.exception.DuplicateReservationException;
import com.twa.reservations.application.exception.ReservationNotFoundException;
import com.twa.reservations.application.exception.UnknownUserException;
import com.twa.reservations.application.port.out.ReservationRepositoryPort;
import com.twa.reservations.application.query.ReservationSearchCriteria;
import com.twa.reservations.application.query.ResultPage;
import com.twa.reservations.domain.model.IdempotencyKey;
import com.twa.reservations.domain.model.Itinerary;
import com.twa.reservations.domain.model.Passenger;
import com.twa.reservations.domain.model.Reservation;
import com.twa.reservations.domain.model.ReservationId;
import com.twa.reservations.domain.model.Segment;
import com.twa.reservations.domain.model.UserId;
import com.twa.reservations.infrastructure.adapter.out.persistence.entity.ItineraryJpaEntity;
import com.twa.reservations.infrastructure.adapter.out.persistence.entity.PassengerJpaEntity;
import com.twa.reservations.infrastructure.adapter.out.persistence.entity.ReservationJpaEntity;
import com.twa.reservations.infrastructure.adapter.out.persistence.entity.ReservationStatusJpa;
import com.twa.reservations.infrastructure.adapter.out.persistence.entity.SegmentJpaEntity;
import com.twa.reservations.infrastructure.adapter.out.persistence.entity.UserJpaEntity;
import com.twa.reservations.infrastructure.adapter.out.persistence.mapper.ItineraryMapper;
import com.twa.reservations.infrastructure.adapter.out.persistence.mapper.PassengerMapper;
import com.twa.reservations.infrastructure.adapter.out.persistence.mapper.ReservationMapper;
import com.twa.reservations.infrastructure.adapter.out.persistence.mapper.SegmentMapper;
import com.twa.reservations.infrastructure.adapter.out.persistence.repository.ItineraryJpaRepository;
import com.twa.reservations.infrastructure.adapter.out.persistence.repository.PassengerJpaRepository;
import com.twa.reservations.infrastructure.adapter.out.persistence.repository.ReservationJpaRepository;
import com.twa.reservations.infrastructure.adapter.out.persistence.repository.SegmentJpaRepository;
import com.twa.reservations.infrastructure.adapter.out.persistence.repository.UserJpaRepository;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.hibernate.exception.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Repository;

/**
 * Outbound adapter that implements {@link ReservationRepositoryPort} on top of
 * PostgreSQL with Spring Data JPA.
 *
 * <p>It is the only place in the system that knows the JPA entities: only
 * domain objects go in and out.
 *
 * <h2>Row reuse</h2>
 * Segments and passengers are shared between reservations, so before inserting
 * it tries to reuse the existing row using the natural keys of the data model:
 * {@code (origin, destination, airline, flight_date)} for the segment and
 * {@code document_number} for the passenger. The itinerary, on the other hand, is
 * always created: the data model defines no natural key for it, because the
 * same combination of legs can be sold at a different price.
 *
 * <h2>Concurrency</h2>
 * <ul>
 *   <li><em>Duplicate reservations:</em> the {@code UNIQUE} on
 *       {@code idempotency_key} blocks them in the database. The losing attempt
 *       gets {@link DuplicateReservationException}.</li>
 *   <li><em>Concurrent updates:</em> {@code @Version} on the entity, with an
 *       explicit check of the version read and translation of
 *       {@link OptimisticLockingFailureException} into
 *       {@link ConcurrentUpdateException}.</li>
 *   <li><em>Shared segments and passengers:</em> {@code INSERT ... ON CONFLICT
 *       DO NOTHING}, so that two concurrent reservations of the same flight do
 *       not step on each other or break the transaction.</li>
 * </ul>
 *
 * <h2>Error translation</h2>
 * Spring/Hibernate exceptions do not cross the port: they are translated into
 * the application layer ones. If they leaked, the use cases would be tied to
 * JPA and the persistence technology could not be changed.
 */
@Repository
public class ReservationPersistenceAdapter implements ReservationRepositoryPort {

    private static final Logger log = LoggerFactory.getLogger(ReservationPersistenceAdapter.class);

    /** Constraint names of the data model, used to translate errors. */
    private static final String UQ_IDEMPOTENCY_KEY = "uq_reservation_user_idempotency_key";

    private static final String FK_RESERVATION_USER = "fk_reservation_user";

    private final ReservationJpaRepository reservationRepository;
    private final ReservationSearchQuery reservationSearch;
    private final ItineraryJpaRepository itineraryRepository;
    private final SegmentJpaRepository segmentRepository;
    private final PassengerJpaRepository passengerRepository;
    private final UserJpaRepository userRepository;
    private final ReservationMapper reservationMapper;
    private final ItineraryMapper itineraryMapper;
    private final SegmentMapper segmentMapper;
    private final PassengerMapper passengerMapper;

    public ReservationPersistenceAdapter(
            ReservationJpaRepository reservationRepository,
            ReservationSearchQuery reservationSearch,
            ItineraryJpaRepository itineraryRepository,
            SegmentJpaRepository segmentRepository,
            PassengerJpaRepository passengerRepository,
            UserJpaRepository userRepository,
            ReservationMapper reservationMapper,
            ItineraryMapper itineraryMapper,
            SegmentMapper segmentMapper,
            PassengerMapper passengerMapper) {
        this.reservationRepository = Objects.requireNonNull(reservationRepository);
        this.reservationSearch = Objects.requireNonNull(reservationSearch);
        this.itineraryRepository = Objects.requireNonNull(itineraryRepository);
        this.segmentRepository = Objects.requireNonNull(segmentRepository);
        this.passengerRepository = Objects.requireNonNull(passengerRepository);
        this.userRepository = Objects.requireNonNull(userRepository);
        this.reservationMapper = Objects.requireNonNull(reservationMapper);
        this.itineraryMapper = Objects.requireNonNull(itineraryMapper);
        this.segmentMapper = Objects.requireNonNull(segmentMapper);
        this.passengerMapper = Objects.requireNonNull(passengerMapper);
    }

    @Override
    public Optional<Reservation> findById(ReservationId reservationId) {
        Objects.requireNonNull(reservationId, "Id is required");
        return reservationRepository.findById(reservationId.value()).map(reservationMapper::toDomain);
    }

    @Override
    public Optional<Reservation> findByIdempotencyKey(UserId owner, IdempotencyKey idempotencyKey) {
        Objects.requireNonNull(owner, "User is required");
        Objects.requireNonNull(idempotencyKey, "Idempotency key is required");
        return reservationRepository
                .findByUserIdAndIdempotencyKey(owner.value(), idempotencyKey.value())
                .map(reservationMapper::toDomain);
    }

    @Override
    public ResultPage<Reservation> search(ReservationSearchCriteria criteria) {
        Objects.requireNonNull(criteria, "Search criteria is required");

        long total = reservationSearch.count(criteria);
        if (total == 0) {
            // With no results there is no point in asking for the page: it saves
            // the second query, which is the expensive one (it fetches the
            // collections).
            return ResultPage.empty(criteria.page(), criteria.size());
        }

        List<Long> pageOfIds = reservationSearch.findPageOfIds(criteria);
        if (pageOfIds.isEmpty()) {
            // A page beyond the end was requested: it is not an error, it is an
            // empty page with the real total.
            return new ResultPage<>(List.of(), criteria.page(), criteria.size(), total);
        }

        return new ResultPage<>(hydrateInOrder(pageOfIds), criteria.page(), criteria.size(), total);
    }

    /**
     * Reads the aggregates of the page and returns them in the order of the ids.
     *
     * <p>{@code IN} does not guarantee order, so restoring it here is what makes
     * the {@code ORDER BY} of the paginated query reach the client.
     */
    private List<Reservation> hydrateInOrder(List<Long> orderedIds) {
        Map<Long, ReservationJpaEntity> byId = new LinkedHashMap<>();
        for (ReservationJpaEntity entity : reservationRepository.findAllByIdIn(orderedIds)) {
            byId.put(entity.getId(), entity);
        }
        return orderedIds.stream()
                .map(byId::get)
                .filter(Objects::nonNull)
                .map(reservationMapper::toDomain)
                .toList();
    }

    @Override
    public Reservation save(Reservation reservation) {
        Objects.requireNonNull(reservation, "Reservation is required");
        return reservation.id().isPresent() ? update(reservation) : insert(reservation);
    }

    private Reservation insert(Reservation reservation) {
        ItineraryJpaEntity itinerary = persistItinerary(reservation.itinerary());
        List<PassengerJpaEntity> passengers =
                reservation.passengers().stream().map(this::resolvePassenger).toList();

        // Lazy reference: the id is enough to write the foreign key, and the use
        // case already resolved it when registering or finding the user. There
        // is no need to fetch the row.
        UserJpaEntity user =
                userRepository.getReferenceById(reservation.userId().value());

        ReservationJpaEntity entity = reservationMapper.toNewEntity(reservation, user, itinerary, passengers);
        try {
            ReservationJpaEntity saved = reservationRepository.saveAndFlush(entity);
            return reservationMapper.toDomain(saved);
        } catch (DataIntegrityViolationException e) {
            throw translateIntegrityViolation(e, reservation);
        }
    }

    private Reservation update(Reservation reservation) {
        ReservationId reservationId = reservation.requireId();
        ReservationJpaEntity entity = reservationRepository
                .findById(reservationId.value())
                .orElseThrow(() -> new ReservationNotFoundException(reservationId));

        // Explicit check: it detects the conflict before touching anything, with
        // the real version in the message. @Version also covers the window
        // between this read and the flush.
        if (entity.getVersion() != reservation.version()) {
            throw new ConcurrentUpdateException(reservationId, reservation.version(), entity.getVersion());
        }

        ItineraryJpaEntity itinerary = resolveItineraryForUpdate(reservation, entity);
        entity.apply(ReservationStatusJpa.fromDomain(reservation.status()), itinerary, reservation.updatedAt());

        try {
            ReservationJpaEntity saved = reservationRepository.saveAndFlush(entity);
            return reservationMapper.toDomain(saved);
        } catch (OptimisticLockingFailureException e) {
            throw new ConcurrentUpdateException(reservationId, reservation.version(), e);
        }
    }

    /**
     * Returns the itinerary to associate in an update: the same one it already
     * had if it did not change, or a new persisted one if the reservation
     * carries another.
     */
    private ItineraryJpaEntity resolveItineraryForUpdate(Reservation reservation, ReservationJpaEntity entity) {
        boolean sameItinerary = reservation
                .itinerary()
                .id()
                .map(id -> id.value() == entity.getItinerary().getId())
                .orElse(false);
        return sameItinerary ? entity.getItinerary() : persistItinerary(reservation.itinerary());
    }

    /** Creates the itinerary, reusing the segments that already exist. */
    private ItineraryJpaEntity persistItinerary(Itinerary itinerary) {
        List<SegmentJpaEntity> segments =
                itinerary.segments().stream().map(this::resolveSegment).toList();
        return itineraryRepository.save(itineraryMapper.toNewEntity(itinerary, segments));
    }

    /**
     * Returns the segment row, creating it if it is the first time that leg is
     * booked.
     *
     * <p>The {@code ON CONFLICT DO NOTHING} of the insert makes the operation
     * safe under concurrency: if another transaction inserted the same leg, it
     * does not fail and the following query finds the other one's row.
     */
    private SegmentJpaEntity resolveSegment(Segment segment) {
        return findSegment(segment).orElseGet(() -> {
            segmentRepository.insertIfAbsent(
                    segment.origin().value(), segment.destination().value(), segment.airline(), segment.departureAt());
            return findSegment(segment)
                    .orElseThrow(() -> new IllegalStateException(
                            "Segment %s was not available after the insert".formatted(segment.naturalKey())));
        });
    }

    private Optional<SegmentJpaEntity> findSegment(Segment segment) {
        return segmentRepository.findByOriginAndDestinationAndAirlineAndDepartureAt(
                segment.origin().value(), segment.destination().value(), segment.airline(), segment.departureAt());
    }

    /**
     * Writes the passenger exactly as it came in the request.
     *
     * <p>It used to reuse the existing row with the same document, and that
     * reuse crossed the trust boundary: the creation response returned the
     * <em>stored</em> data, so sending another person's document answered with
     * their real first name, last name and birth date. Conversely, registering
     * a document with fake data first imposed that data on the legitimate
     * reservation that came later.
     *
     * <p>What is lost is one row per repeated passenger. What is gained is that
     * the representation that goes out is exactly the one that came in, and
     * that the document can be stored encrypted: a column encrypted with a
     * random IV is not searchable, so deduplication by document was no longer
     * possible anyway.
     *
     * <p>Reconciling a passenger's identity across reservations is still
     * desirable, but as an internal server-side process and not as an
     * observable effect of creation.
     */
    private PassengerJpaEntity resolvePassenger(Passenger passenger) {
        return passengerRepository.save(passengerMapper.toNewEntity(passenger));
    }

    /**
     * Translates an integrity violation into the matching application
     * exception, depending on which constraint of the data model was broken.
     */
    private RuntimeException translateIntegrityViolation(DataIntegrityViolationException e, Reservation reservation) {
        String constraint = constraintNameOf(e);
        log.debug("Integrity violation while inserting the reservation (constraint={})", constraint);

        if (matches(constraint, UQ_IDEMPOTENCY_KEY)) {
            return new DuplicateReservationException(reservation.idempotencyKey(), e);
        }
        if (matches(constraint, FK_RESERVATION_USER)) {
            return new UnknownUserException(reservation.userId(), e);
        }
        return e;
    }

    private static String constraintNameOf(DataIntegrityViolationException e) {
        Throwable cause = e.getCause();
        while (cause != null) {
            if (cause instanceof ConstraintViolationException violation && violation.getConstraintName() != null) {
                return violation.getConstraintName();
            }
            cause = cause.getCause();
        }
        // Without a constraint name we fall back to the message, which in PostgreSQL includes it.
        return e.getMostSpecificCause().getMessage();
    }

    private static boolean matches(String constraintOrMessage, String expectedConstraint) {
        return constraintOrMessage != null
                && constraintOrMessage.toLowerCase(Locale.ROOT).contains(expectedConstraint);
    }
}
