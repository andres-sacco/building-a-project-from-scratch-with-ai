package com.twa.reservations.infrastructure.adapter.out.persistence;

import com.twa.reservations.application.query.ReservationSearchCriteria;
import com.twa.reservations.domain.model.Email;
import com.twa.reservations.domain.model.ReservationStatus;
import com.twa.reservations.infrastructure.cache.CacheKeys;
import com.twa.reservations.infrastructure.cache.CacheStore;
import com.twa.reservations.infrastructure.logging.LogFields;
import com.twa.reservations.infrastructure.logging.LogSanitizer;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Decorator that caches <strong>only the count</strong> of the listing.
 * <strong>It is entry P1 of the bottleneck analysis.</strong>
 *
 * <p>{@code GET /v1/reservations} is the most expensive endpoint in the system:
 * three queries per request, two of them with the join
 * {@code reservation → itinerary → itinerary_segment → segment} filtering on
 * {@code leg_order = 0}. Without filters, the count scans the whole table. And it
 * is the endpoint that frontends call on every screen load, with the same
 * default filters over and over.
 *
 * <p>Under concurrency the saving that matters is not the query latency but
 * the connection: with {@code maximum-pool-size: 20} and virtual threads, the
 * scarce resource is the pool, and a query that is not run is a connection
 * left free for another request.
 *
 * <h2>What is cached and what is not</h2>
 * <ul>
 *   <li><b>Yes:</b> the scalar {@code count(criteria)}. It is the expensive half
 *       of the request, it is a {@code long} and it holds no personal
 *       data.</li>
 *   <li><b>No:</b> neither the ids nor the page bodies. Two independent
 *       reasons, each one enough: the cardinality explodes (filters × page ×
 *       size × order) against a bounded memory, and the representation carries
 *       {@code documentNumber} and {@code birthDate} of up to 100 passengers per
 *       entry.</li>
 * </ul>
 *
 * <h2>The key ignores pagination</h2>
 * The total does not depend on {@code page}, {@code size} or the order, so the
 * five pages a user goes through share a single entry. That is what keeps the
 * hit rate high with few live entries: ~100 B per filter combination, in the
 * order of hundreds of KB.
 *
 * <h2>Invalidation: none, only TTL</h2>
 * Invalidating on write would require knowing which filters a new reservation
 * matches, which is impossible without scanning the keys. And it is not
 * needed: the total of a pagination is a hint for the UI, not a business
 * invariant. Showing 1,204 when there are 1,205 for half a minute breaks
 * nothing. That is the whole justification for the short TTL, and it is the
 * reason this cache is safe without active invalidation.
 *
 * <h2>Zero is not cached</h2>
 * {@link ReservationPersistenceAdapter#search} stops without asking for the
 * page when the total is zero. Serving a stale zero would hide real
 * reservations (typically, the ones the user just created) for the whole TTL
 * window, and that is no longer "an outdated hint" but a wrong empty page. A
 * count that returns zero is also the cheap case: there are no rows to
 * aggregate.
 *
 * <h2>What this cache does not fix</h2>
 * Indexes are missing on {@code reservation(created_at DESC, id DESC)} (the
 * default order) and on {@code segment(flight_date)}. With a growing
 * {@code OFFSET} the listing degrades anyway, because each page is a different
 * query and this decorator serves none of them. The cache hides part of the
 * problem; the indexes fix it.
 */
public class CachingReservationSearchQuery implements ReservationSearchQuery {

    private static final Logger log = LoggerFactory.getLogger(CachingReservationSearchQuery.class);

    private final ReservationSearchQuery delegate;
    private final CacheStore cache;
    private final Duration ttl;

    public CachingReservationSearchQuery(ReservationSearchQuery delegate, CacheStore cache, Duration ttl) {
        this.delegate = Objects.requireNonNull(delegate, "Delegate is required");
        this.cache = Objects.requireNonNull(cache, "Cache store is required");
        this.ttl = Objects.requireNonNull(ttl, "TTL is required");
        if (ttl.isNegative() || ttl.isZero()) {
            throw new IllegalArgumentException("TTL must be positive");
        }
    }

    @Override
    public long count(ReservationSearchCriteria criteria) {
        String key = keyOf(criteria);

        Long cached = cache.get(key).map(CachingReservationSearchQuery::parse).orElse(null);
        if (cached != null) {
            return cached;
        }

        long total = delegate.count(criteria);
        if (total > 0) {
            cache.put(key, Long.toString(total), ttl);
        }
        log.trace("Listing total resolved against the database: {}", total);
        return total;
    }

    /**
     * Always goes to the database. Caching the page is exactly what the
     * sensitive-data restriction and the memory bound rule out.
     */
    @Override
    public List<Long> findPageOfIds(ReservationSearchCriteria criteria) {
        return delegate.findPageOfIds(criteria);
    }

    /**
     * Key built from the normalized filters, without pagination or order.
     *
     * <p>The statuses are sorted: {@code {PENDING, CONFIRMED}} and
     * {@code {CONFIRMED, PENDING}} are the same filter and must produce the
     * same key, or the cache stores the same thing twice and hits half the
     * time.
     */
    static String keyOf(ReservationSearchCriteria criteria) {
        String descriptor = new StringBuilder()
                .append("user=")
                .append(criteria.userEmail().map(Email::value).orElse(""))
                .append("|statuses=")
                .append(criteria.statuses().stream()
                        .map(ReservationStatus::name)
                        .sorted()
                        .collect(Collectors.joining(",")))
                .append("|from=")
                .append(criteria.departureFrom().map(Object::toString).orElse(""))
                .append("|to=")
                .append(criteria.departureTo().map(Object::toString).orElse(""))
                .toString();
        return CacheKeys.RESERVATION_COUNT_PREFIX + CacheKeys.digest(descriptor);
    }

    /** An unreadable value is a miss, not an error: the listing goes on against the database. */
    private static Long parse(String raw) {
        try {
            return Long.valueOf(raw);
        } catch (NumberFormatException e) {
            log.atDebug()
                    .addKeyValue(LogFields.EVENT, "cache.unreadable")
                    .addKeyValue(LogFields.CACHE, "reservation-count")
                    .addKeyValue("raw", LogSanitizer.sanitize(raw, 64))
                    .log("Unreadable cached total: treated as a miss");
            return null;
        }
    }
}
