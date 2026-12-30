package com.twa.reservations.application.service;

import com.twa.reservations.application.audit.AuditAction;
import com.twa.reservations.application.audit.AuditEntry;
import com.twa.reservations.application.port.in.CreateReservationCommand;
import com.twa.reservations.application.port.in.CreateReservationResult;
import com.twa.reservations.application.port.out.AuditTrailPort;
import com.twa.reservations.application.port.out.EventOutboxPort;
import com.twa.reservations.application.port.out.ReservationRepositoryPort;
import com.twa.reservations.application.port.out.UserRepositoryPort;
import com.twa.reservations.domain.event.ReservationCreated;
import com.twa.reservations.domain.model.IdempotencyKey;
import com.twa.reservations.domain.model.Itinerary;
import com.twa.reservations.domain.model.Passenger;
import com.twa.reservations.domain.model.Reservation;
import com.twa.reservations.domain.model.User;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The transactional part of the creation: database only, no network.
 *
 * <h2>Why it is separate from the use case</h2>
 * Airport validation is HTTP against an external service: up to three
 * attempts and ~6.5 s worst case <em>per city</em>. Inside the transaction, a
 * three-segment itinerary against a degraded catalog holds a pool connection
 * for ~26 s; with {@code maximum-pool-size: 20}, twenty such requests exhaust
 * the pool and the whole API returns errors (including the {@code GET}s, which
 * neither touch the catalog nor write anything).
 *
 * <p>The outbox {@code INSERT} made the picture worse: it added one more write
 * to that long transaction. With the call outside, the transaction lasts as
 * long as a few SQL statements.
 *
 * <p>The split is into two beans and not two methods of the same class
 * because {@code @Transactional} is applied through a proxy: a
 * self-invocation does not open a transaction, and the bug would be invisible.
 * {@code HexagonalArchitectureTest} enforces the rule: no transactional class
 * can reach {@code AirportCatalogPort}.
 */
@Service
class CreateReservationTransaction {

    private static final Logger log = LoggerFactory.getLogger(CreateReservationTransaction.class);

    private final ReservationRepositoryPort reservationRepository;
    private final UserRepositoryPort userRepository;
    private final ItineraryAssembler itineraryAssembler;
    private final EventOutboxPort eventOutbox;
    private final AuditTrailPort auditTrail;

    CreateReservationTransaction(
            ReservationRepositoryPort reservationRepository,
            UserRepositoryPort userRepository,
            ItineraryAssembler itineraryAssembler,
            EventOutboxPort eventOutbox,
            AuditTrailPort auditTrail) {
        this.reservationRepository = Objects.requireNonNull(reservationRepository);
        this.userRepository = Objects.requireNonNull(userRepository);
        this.itineraryAssembler = Objects.requireNonNull(itineraryAssembler);
        this.eventOutbox = Objects.requireNonNull(eventOutbox);
        this.auditTrail = Objects.requireNonNull(auditTrail);
    }

    /**
     * Looks up the user, resolves idempotency, persists, enqueues the event
     * and audits. All in one transaction.
     *
     * <p>The {@code enqueue} goes into this same transaction, and that is what
     * prevents a phantom event from being emitted: if the commit fails (a
     * {@code UNIQUE}, an optimistic conflict, a dropped connection) the event
     * goes away with the rollback.
     */
    // timeout = 1: the ceiling for the WHOLE set, not for each statement. The
    // driver's statement_timeout bounds each one; without this one, six
    // statements of 1.9 s each still add up to twelve seconds with a pool
    // connection held.
    //
    // One second and not two because this number IS the persistence line of
    // the request budget: six reads and writes by unique index have no right
    // to take longer, and a ceiling higher than what was budgeted turns the
    // budget into a statement of intent. The driver's 2 s statement_timeout
    // stays as a safety net in case a statement goes beyond what was
    // expected.
    @Transactional(timeout = 1)
    CreateReservationResult apply(
            CreateReservationCommand command, Itinerary itinerary, List<Passenger> passengers, Instant now) {
        IdempotencyKey idempotencyKey = IdempotencyKey.of(command.idempotencyKey());

        // The user is LOOKED UP, not registered yet. The idempotency key is
        // resolved within the user, so we need to know who it is; but
        // registering it here would make any invalid request leave a row in
        // the master data. A user that does not exist cannot have used the key
        // before either, so skipping the lookup in that case is correct and
        // not just cheap.
        Optional<User> registered = userRepository.findByEmail(command.actor().email());
        Optional<Reservation> alreadyCreated = registered.flatMap(
                user -> reservationRepository.findByIdempotencyKey(user.requireId(), idempotencyKey));
        if (alreadyCreated.isPresent()) {
            Reservation existing = alreadyCreated.get();
            log.atInfo()
                    .addKeyValue("event", "reservation.replayed")
                    .addKeyValue("idempotencyKey", idempotencyKey.value())
                    .addKeyValue("reservationId", existing.requireId().value())
                    .addKeyValue("userId", existing.userId().value())
                    .addKeyValue("reservationVersion", existing.version())
                    .log("Retry with the same idempotency key: returning the existing reservation");
            return CreateReservationResult.alreadyExisted(existing);
        }

        User user = userRepository.findOrRegister(itineraryAssembler.toUser(command.actor(), now));
        Reservation reservation = Reservation.create(user, idempotencyKey, itinerary, passengers, now);
        Reservation saved = reservationRepository.save(reservation);

        eventOutbox.enqueue(List.of(ReservationCreated.of(saved)));
        auditTrail.record(AuditEntry.allowed(
                AuditAction.RESERVATION_CREATED,
                command.actor().email(),
                saved.requireId().toString(),
                saved.version(),
                now));

        // The user is identified by their internal id and not by their email:
        // these logs leave the perimeter toward the observability SaaS, which
        // has no reason to inherit regulated personal data.
        //
        // One field per piece of data. The `message` is fixed text: having the
        // data interpolated inside the message was what forced a different
        // regular expression per line format to be able to filter by
        // reservation or by user. The four domain events now carry the SAME
        // set of required fields (`reservationId`, `userId`,
        // `reservationVersion`), which is what lets us ask "everything that
        // happened to user 4471" and get the four things, not one.
        log.atInfo()
                .addKeyValue("event", "reservation.created")
                .addKeyValue("reservationId", saved.requireId().value())
                .addKeyValue("userId", saved.userId().value())
                .addKeyValue("reservationVersion", saved.version())
                .addKeyValue("itinerary.origin", saved.itinerary().origin().value())
                .addKeyValue(
                        "itinerary.destination", saved.itinerary().destination().value())
                .addKeyValue("passengers", saved.passengers().size())
                .log("Reservation created");
        return CreateReservationResult.created(saved);
    }
}
