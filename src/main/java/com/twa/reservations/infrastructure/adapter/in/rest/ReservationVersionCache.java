package com.twa.reservations.infrastructure.adapter.in.rest;

import com.twa.reservations.domain.model.ReservationId;
import com.twa.reservations.infrastructure.cache.CacheKeys;
import com.twa.reservations.infrastructure.cache.CacheStore;
import com.twa.reservations.infrastructure.logging.LogFields;
import com.twa.reservations.infrastructure.logging.LogSanitizer;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Cache of the version of a reservation, to respond {@code 304}.
 * <strong>It is entry P2 of the bottleneck analysis.</strong>
 *
 * <h2>What problem it solves, and which it does not</h2>
 * {@code GET /v1/reservations/{id}} is the most called endpoint (every
 * frontend refreshes the reservation the user is looking at), but its query is
 * a primary key lookup: expensive in hydration (five tables with
 * {@code @EntityGraph}), not in search. And its body is exactly what the
 * constraint forbids caching: {@code PassengerResponse} exposes
 * {@code documentNumber} and {@code birthDate} of natural persons, on an API
 * that does not have authentication yet.
 *
 * <p>So the body is not cached: <strong>the version number</strong> is. A
 * request with a matching {@code If-None-Match} is answered with
 * {@code 304 Not Modified} with a {@code GET} to the cache, without touching
 * PostgreSQL, without hydrating five tables and without serializing a single
 * passenger field. In a listing the user leaves open with periodic refresh,
 * most refreshes are 304.
 *
 * <p>What is stored is an integer. There is nothing to protect: ~90 B per
 * entry, and even with 100k hot reservations it is ~9 MB.
 *
 * <h2>Why it lives in the REST adapter and not behind the port</h2>
 * Because {@code ReservationRepositoryPort} is used equally by reads and
 * writes, and a rule of this design is that <em>the write path never reads
 * from the cache</em> (see below). A decorator over the port cannot tell who
 * is calling. Besides, {@code ETag} / {@code If-None-Match} is HTTP
 * vocabulary: resolving a conditional request is the job of the inbound
 * adapter, just like translating {@code If-Match} into
 * {@code expectedVersion}.
 *
 * <h2>The interaction with optimistic locking</h2>
 * This is where a badly built cache generates exactly the {@code 409} the
 * system wants to avoid. If the cached version became stale (it says 7, the
 * real one is 8), a client with {@code If-None-Match: "7"} would receive
 * {@code 304}, keep its old representation and in the {@code PUT} would send
 * {@code If-Match: "7"} → avoidable 409. It would be worse than not caching.
 *
 * <p>Three rules close it:
 * <ol>
 *   <li><b>The write deletes the key, it does not update it.</b> A
 *       {@link #forget(ReservationId)} is idempotent and safe against partial
 *       failures; a {@code SET} with a wrong value stays stuck until it
 *       expires.</li>
 *   <li><b>Short TTL anyway</b> (60 s by default), as a safety net: if an
 *       invalidation is lost (the process crashes between the commit and the
 *       deletion, or Redis does not respond), the damage is limited to one
 *       minute instead of being permanent.</li>
 *   <li><b>The write path never reads from here.</b> The use cases that
 *       modify still read with {@code findById()} inside their transaction,
 *       against PostgreSQL. This cache is used only to answer
 *       {@code If-None-Match}.</li>
 * </ol>
 *
 * <p>With that, the worst case of a stale entry is a {@code 200} with a fresh
 * body instead of a {@code 304}: a saving is lost, no conflict is generated.
 */
public class ReservationVersionCache {

    private static final Logger log = LoggerFactory.getLogger(ReservationVersionCache.class);

    private final CacheStore cache;
    private final Duration ttl;

    public ReservationVersionCache(CacheStore cache, Duration ttl) {
        this.cache = Objects.requireNonNull(cache, "The cache store is required");
        this.ttl = Objects.requireNonNull(ttl, "The TTL is required");
        if (ttl.isNegative() || ttl.isZero()) {
            throw new IllegalArgumentException("The TTL must be positive");
        }
    }

    /** Known version of the reservation, if it is current in the cache. */
    public OptionalLong find(ReservationId reservationId) {
        Objects.requireNonNull(reservationId, "The id is required");
        Optional<String> raw = cache.get(keyOf(reservationId));
        if (raw.isEmpty()) {
            return OptionalLong.empty();
        }
        try {
            return OptionalLong.of(Long.parseLong(raw.get()));
        } catch (NumberFormatException e) {
            log.atDebug()
                    .addKeyValue(LogFields.EVENT, "cache.unreadable")
                    .addKeyValue(LogFields.CACHE, "reservation-version")
                    .addKeyValue(LogFields.RESERVATION_ID, reservationId.value())
                    .addKeyValue("raw", LogSanitizer.sanitize(raw.get(), 64))
                    .log("Unreadable cached version: treated as a miss");
            return OptionalLong.empty();
        }
    }

    /** Stores the version read from the source. */
    public void remember(ReservationId reservationId, long version) {
        Objects.requireNonNull(reservationId, "The id is required");
        cache.put(keyOf(reservationId), Long.toString(version), ttl);
    }

    /**
     * Deletes the version: every operation that writes calls it, after the use
     * case returned (that is, with the transaction already committed).
     */
    public void forget(ReservationId reservationId) {
        Objects.requireNonNull(reservationId, "The id is required");
        cache.evict(keyOf(reservationId));
    }

    private static String keyOf(ReservationId reservationId) {
        return CacheKeys.RESERVATION_VERSION_PREFIX + reservationId.value();
    }
}
