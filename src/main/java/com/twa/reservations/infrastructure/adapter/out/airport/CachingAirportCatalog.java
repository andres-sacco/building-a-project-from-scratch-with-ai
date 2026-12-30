package com.twa.reservations.infrastructure.adapter.out.airport;

import com.twa.reservations.application.exception.AirportCatalogUnavailableException;
import com.twa.reservations.application.port.out.AirportCatalogPort;
import com.twa.reservations.domain.model.AirportCode;
import com.twa.reservations.infrastructure.cache.CacheKeys;
import com.twa.reservations.infrastructure.cache.CacheStore;
import com.twa.reservations.infrastructure.logging.LogFields;
import com.twa.reservations.infrastructure.logging.LogSanitizer;
import com.twa.reservations.infrastructure.resilience.DegradationRecorder;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Cache and <em>stale-while-error</em> over the airport master data. It is the
 * outermost layer of the adapter: the one that implements the port and the
 * only one that decides what to answer.
 *
 * <p>The cache goes outside everything (the circuit, the bulkhead, the retry),
 * and that is a choice, not an inheritance: a hit must not consume a circuit
 * call or a bulkhead permit, because it does not touch the network. If the
 * circuit were above it, an open circuit would stop serving data that was
 * stored and fresh, which is the worst possible outcome. And
 * <em>stale-while-error</em> <strong>needs</strong> to be above the circuit to
 * be able to react to its rejection: the fallback is a wrapper around
 * everything else.
 *
 * <h2>Three things changed from the previous version, and all three are audit
 * findings</h2>
 *
 * <ol>
 *   <li><strong>The fallback is no longer the slow path.</strong> Before, the
 *       source was called and only in the {@code catch} was the stale value
 *       served: every city, on every request, paid the full attempts again
 *       before falling back to <em>stale</em>. A {@code POST} with the catalog
 *       down and the cache populated returned {@code 201} after ~86 s. Now
 *       there are two cuts: the circuit, which makes the call cost
 *       microseconds, and {@link #originAvailable}, which with the circuit open
 *       avoids even going down the chain.</li>
 *   <li><strong>The {@code catch} was narrowed.</strong> It caught
 *       {@code RuntimeException}, so an expired credential stayed hidden for
 *       hours behind stale data and later came out as a generic {@code 500}.
 *       Now only what the resolver marked as unavailable is covered; a broken
 *       integration goes up.</li>
 *   <li><strong>The grace window is only for positives.</strong> Serving a
 *       stale negative rejects a valid reservation with a
 *       {@code 400 UNKNOWN_AIRPORT} that tells the user to fix an itinerary
 *       that was fine: it is not retryable and it lies about the cause. It is
 *       the most expensive mistake this system can make. An expired negative
 *       with the source down is answered with {@code 503} +
 *       {@code Retry-After}, which is retryable and honest. Negatives are
 *       stored <strong>without</strong> a grace window, so a stale negative
 *       structurally does not exist.</li>
 * </ol>
 *
 * <p>And no degraded response is silent: each one goes through
 * {@link DegradationRecorder}, which leaves a metric, a {@code WARN} and the
 * flag the edge turns into {@code X-Degraded}.
 */
public class CachingAirportCatalog implements AirportCatalogPort {

    private static final Logger log = LoggerFactory.getLogger(CachingAirportCatalog.class);

    /** Name of the dependency in the metric and in the {@code X-Degraded} header. */
    public static final String DEPENDENCY = "airport-catalog";

    private static final char SEPARATOR = '@';

    private final CityResolver delegate;
    private final CacheStore cache;
    private final Ttl ttl;
    private final Clock clock;
    private final DegradationRecorder degradation;
    private final BooleanSupplier originAvailable;

    public CachingAirportCatalog(
            CityResolver delegate,
            CacheStore cache,
            Ttl ttl,
            Clock clock,
            DegradationRecorder degradation,
            BooleanSupplier originAvailable) {
        this.delegate = Objects.requireNonNull(delegate, "Delegate is required");
        this.cache = Objects.requireNonNull(cache, "Cache store is required");
        this.ttl = Objects.requireNonNull(ttl, "TTL is required");
        this.clock = Objects.requireNonNull(clock, "Clock is required");
        this.degradation = Objects.requireNonNull(degradation, "Degradation recorder is required");
        this.originAvailable = Objects.requireNonNull(originAvailable, "Source probe is required");
    }

    /** Without a circuit or real metrics: the one the decorator tests use. */
    public CachingAirportCatalog(CityResolver delegate, CacheStore cache, Ttl ttl, Clock clock) {
        this(delegate, cache, ttl, clock, new DegradationRecorder(new SimpleMeterRegistry()), () -> true);
    }

    @Override
    public Set<AirportCode> unknown(Collection<AirportCode> codes) {
        Objects.requireNonNull(codes, "Codes are required");
        if (codes.isEmpty()) {
            return Set.of();
        }

        Instant now = clock.instant();
        Set<AirportCode> wanted = new LinkedHashSet<>(codes);
        wanted.remove(null);

        // A single batched read and not one per city: with Redis down, eleven
        // serial reads were 2.2 s of the budget spent on a component whose
        // contribution is saving time.
        Map<String, String> raw =
                cache.getAll(wanted.stream().map(CachingAirportCatalog::keyOf).toList());

        Set<AirportCode> unknown = new LinkedHashSet<>();
        Map<AirportCode, Entry> stale = new LinkedHashMap<>();
        Set<AirportCode> toResolve = new LinkedHashSet<>();

        for (AirportCode code : wanted) {
            Optional<Entry> cached = Optional.ofNullable(raw.get(keyOf(code))).flatMap(Entry::parse);
            if (cached.isPresent() && cached.get().isFreshAt(now)) {
                if (!cached.get().exists()) {
                    unknown.add(code);
                }
                continue;
            }
            cached.ifPresent(entry -> stale.put(code, entry));
            toResolve.add(code);
        }

        if (toResolve.isEmpty()) {
            return Set.copyOf(unknown);
        }

        Map<String, CityResolution> resolutions = resolve(toResolve);

        Set<AirportCode> unresolved = new LinkedHashSet<>();
        for (AirportCode code : toResolve) {
            CityResolution resolution =
                    resolutions.getOrDefault(code.value(), CityResolution.unavailable("no response"));
            if (resolution.isKnown()) {
                remember(code, resolution.exists(), now);
                if (!resolution.exists()) {
                    unknown.add(code);
                }
            } else if (servedFromGraceWindow(code, stale.get(code), resolution.reason(), now)) {
                // Only positives get here: it exists and is served as such.
                log.debug("City {} served from the grace window", code);
            } else {
                unresolved.add(code);
            }
        }

        if (!unresolved.isEmpty()) {
            // No fallback possible: fail openly. Returning 'exists' would be
            // making data up and returning 'does not exist' would reject a
            // valid reservation with an error the client cannot fix.
            degradation.exhausted(DEPENDENCY, "no_fallback", "no stored data for " + codesOf(unresolved));
            throw new AirportCatalogUnavailableException(
                    "Could not verify %s against the airport master data".formatted(codesOf(unresolved)));
        }

        return Set.copyOf(unknown);
    }

    /**
     * Goes down the chain, unless we already know the source is down.
     *
     * <p>This cut is the "the source is not there" memory the fallback did not
     * have. The circuit already makes the call cheap; this makes it
     * nonexistent, and it also covers the gap the circuit does not cover on its
     * own: with a warm cache, the first minutes of an outage produce very few
     * real calls, so the circuit takes a while to gather the votes it needs to
     * open. When it finally opens, this shortcut means no city pays for the
     * trip again.
     */
    private Map<String, CityResolution> resolve(Set<AirportCode> toResolve) {
        if (!originAvailable.getAsBoolean()) {
            Map<String, CityResolution> shortCircuited = new LinkedHashMap<>();
            toResolve.forEach(code -> shortCircuited.put(code.value(), CityResolution.unavailable("circuit_open")));
            return shortCircuited;
        }
        return delegate.resolve(toResolve.stream().map(AirportCode::value).toList());
    }

    /**
     * Serves the last known value, if there is one, it is positive and it is
     * within the window.
     *
     * @return {@code true} if the answer was resolved by the fallback
     */
    private boolean servedFromGraceWindow(AirportCode code, Entry entry, String reason, Instant now) {
        if (entry == null || !entry.exists()) {
            return false;
        }
        Instant graceUntil = entry.freshUntil().plus(ttl.staleWindow());
        if (!now.isBefore(graceUntil)) {
            return false;
        }
        degradation.served(
                DEPENDENCY,
                reason,
                "serving the last known value of " + code.value(),
                Duration.between(entry.freshUntil(), now));
        return true;
    }

    private void remember(AirportCode code, boolean exists, Instant now) {
        Duration freshFor = exists ? ttl.positive() : ttl.negative();
        // Positives are stored with the grace window on top; negatives,
        // without it: an expired negative has to disappear, not survive to
        // reject a valid reservation.
        Duration keepFor = exists ? freshFor.plus(ttl.staleWindow()) : freshFor;
        cache.put(keyOf(code), new Entry(exists, now.plus(freshFor)).serialize(), keepFor);
    }

    /**
     * Deletes the entry for a code. The request path does not use it: it is
     * there for operations and for tests, where a cache that cannot be cleared
     * forces you to wait for the TTL.
     */
    public void invalidate(AirportCode code) {
        if (code != null) {
            cache.evict(keyOf(code));
        }
    }

    private static String keyOf(AirportCode code) {
        return CacheKeys.CITY_PREFIX + code.value();
    }

    private static String codesOf(Collection<AirportCode> codes) {
        return codes.stream()
                .map(AirportCode::value)
                .reduce((a, b) -> a + ", " + b)
                .orElse("");
    }

    /**
     * The three durations of the city cache.
     *
     * @param positive    how long an "exists" is valid
     * @param negative    how long a "does not exist" is valid: shorter, because
     *                    a code that does not exist today can be added and the
     *                    cost of being wrong is rejecting a valid reservation
     * @param staleWindow how much longer an expired positive can be served if
     *                    the source does not answer. <strong>It does not apply
     *                    to negatives</strong>
     */
    public record Ttl(Duration positive, Duration negative, Duration staleWindow) {

        public Ttl {
            requirePositive(positive, "The TTL for positives");
            requirePositive(negative, "The TTL for negatives");
            Objects.requireNonNull(staleWindow, "Grace window is required");
            if (staleWindow.isNegative()) {
                throw new IllegalArgumentException("Grace window cannot be negative");
            }
        }

        private static void requirePositive(Duration value, String what) {
            Objects.requireNonNull(value, what + " is required");
            if (value.isNegative() || value.isZero()) {
                throw new IllegalArgumentException(what + " must be positive");
            }
        }
    }

    /**
     * What is stored: a boolean and the instant until which it is fresh.
     * Nothing sensitive, and readable by eye from {@code redis-cli}.
     */
    private record Entry(boolean exists, Instant freshUntil) {

        String serialize() {
            return exists + String.valueOf(SEPARATOR) + freshUntil.toEpochMilli();
        }

        static Optional<Entry> parse(String raw) {
            int separator = raw.indexOf(SEPARATOR);
            if (separator < 0) {
                return Optional.empty();
            }
            try {
                return Optional.of(new Entry(
                        Boolean.parseBoolean(raw.substring(0, separator)),
                        Instant.ofEpochMilli(Long.parseLong(raw.substring(separator + 1)))));
            } catch (NumberFormatException e) {
                // The value is sanitized and capped. Redis is a shared store
                // reachable over the network: whoever writes there can forge
                // records with line breaks, with no length limit, in a DEBUG
                // that is turned on with a property (finding 7).
                log.atDebug()
                        .addKeyValue(LogFields.EVENT, "cache.unreadable")
                        .addKeyValue(LogFields.CACHE, "city-catalog")
                        .addKeyValue("raw", LogSanitizer.sanitize(raw, 64))
                        .log("Unreadable cache entry: treated as a miss");
                return Optional.empty();
            }
        }

        boolean isFreshAt(Instant now) {
            return now.isBefore(freshUntil);
        }
    }
}
