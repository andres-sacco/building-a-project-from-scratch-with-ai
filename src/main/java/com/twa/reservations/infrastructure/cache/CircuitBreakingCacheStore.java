package com.twa.reservations.infrastructure.cache;

import com.twa.reservations.infrastructure.logging.LogFields;
import com.twa.reservations.infrastructure.logging.LogSanitizer;
import com.twa.reservations.infrastructure.logging.Throwables;
import com.twa.reservations.infrastructure.resilience.Circuit;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Turns a store that fails into one that degrades, and puts a circuit on it.
 *
 * <p>It is the place where the decision that used to be inside
 * {@code RedisCacheStore} now lives: what to do when the cache does not
 * respond. Separating it from the store is what lets the circuit really exist:
 * with the store swallowing the errors, the circuit saw 100% of the calls as
 * successful.
 *
 * <p><strong>Why there is a circuit for an optional component.</strong> It is
 * not about correctness but about latency: with Redis down, a {@code POST}
 * makes up to eleven reads and eleven writes of cities plus the version, and
 * each one pays the 200 ms timeout. That is seconds of pure waiting for a
 * component whose contribution is saving time. With the circuit open, they
 * cost zero.
 *
 * <p><strong>There are no retries, and it is not an oversight</strong>: the
 * "retry" of a cache is going to the source, which is what happens anyway on a
 * miss. Insisting pays the timeout again for optional data.
 *
 * <h2>The fallback is by key prefix, and the distinction matters</h2>
 * City keys fall back to a bounded in-memory store; the others do not. The
 * reason is not size: {@code rsv:ver:*} is invalidated <em>actively</em> on
 * every write, and a per-instance copy does not receive that invalidation.
 * With N instances, an {@code ETag} served from the memory of A after B
 * modified the reservation produces a {@code 412} on a correct
 * {@code If-Match}, or worse, a {@code 304} on a resource that changed. A
 * degraded cache can afford to be slow; it cannot afford to be inconsistent.
 * For those keys, the open circuit means a <strong>miss</strong>, which is
 * always correct.
 *
 * <p>The city L1 is written <strong>always</strong>, not only in an
 * emergency. If it were populated only when Redis goes down, it would start
 * empty right when it is needed: the first request for each city (the one
 * that matters) would find nothing, and a Redis outage would take down the
 * catalog's <em>stale-while-error</em>, which is the only defense of the
 * request path.
 */
public final class CircuitBreakingCacheStore implements CacheStore {

    private static final Logger log = LoggerFactory.getLogger(CircuitBreakingCacheStore.class);

    /**
     * "Already warned in this request" mark.
     *
     * <p>The degradation {@code WARN} was <b>per failed operation</b>, and a
     * {@code POST} makes up to 16 cache operations: with Redis down, that is
     * ~1.6M lines/day over the 100,000 requests of the design's volume
     * scenario, that is, <b>twelve times the whole daily budget</b>, at a level
     * that is enabled in production. A budget that breaks the day the log is
     * needed is a budget that does not exist: the ingestion quota drops lines,
     * and the ones dropped are the ones from the incident.
     *
     * <p>It warns once per request. The exact count of degraded operations is
     * still in {@code reservations.cache.errors}, which is where it belongs: it
     * is a number, not a story. It is the same decision that
     * {@code OutboxDispatchScheduler} had already made and documented for the
     * skipped tick.
     */
    private static final ThreadLocal<Boolean> WARNED = new ThreadLocal<>();

    private final CacheStore remote;
    private final CacheStore localFallback;
    private final String localPrefix;
    private final Circuit circuit;
    private final Consumer<String> onFailure;

    /**
     * @param localFallback in-memory store for the keys of
     *                      {@code localPrefix}, or {@code null} if this
     *                      instance has no local fallback
     */
    public CircuitBreakingCacheStore(
            CacheStore remote,
            Circuit circuit,
            Consumer<String> onFailure,
            CacheStore localFallback,
            String localPrefix) {
        this.remote = Objects.requireNonNull(remote, "The remote store is required");
        this.circuit = Objects.requireNonNull(circuit, "The circuit is required");
        this.onFailure = Objects.requireNonNull(onFailure, "The failure callback is required");
        this.localFallback = localFallback;
        this.localPrefix = localPrefix;
    }

    @Override
    public Optional<String> get(String key) {
        try {
            Optional<String> value = circuit.execute(() -> remote.get(key));
            if (value.isEmpty() && hasLocal(key)) {
                // Remote miss with a populated L1: it happens when Redis lost
                // the key (eviction, restart) and ours is still valid.
                return localFallback.get(key);
            }
            return value;
        } catch (CallNotPermittedException e) {
            return fromLocal("get", key);
        } catch (RuntimeException e) {
            degrade("get", key, e);
            return fromLocal("get", key);
        }
    }

    @Override
    public Map<String, String> getAll(Collection<String> keys) {
        if (keys.isEmpty()) {
            return Map.of();
        }
        try {
            Map<String, String> found = circuit.execute(() -> remote.getAll(keys));
            if (localFallback == null) {
                return found;
            }
            Map<String, String> merged = new LinkedHashMap<>(found);
            for (String key : keys) {
                if (!merged.containsKey(key) && isLocal(key)) {
                    localFallback.get(key).ifPresent(value -> merged.put(key, value));
                }
            }
            return merged;
        } catch (CallNotPermittedException e) {
            return localAll(keys);
        } catch (RuntimeException e) {
            degrade("getAll", keys.iterator().next(), e);
            return localAll(keys);
        }
    }

    @Override
    public void put(String key, String value, Duration ttl) {
        // The L1 is written first and always: that is what keeps it warm for
        // the day Redis is not there.
        if (isLocal(key)) {
            localFallback.put(key, value, ttl);
        }
        try {
            circuit.execute(() -> {
                remote.put(key, value, ttl);
                return null;
            });
        } catch (CallNotPermittedException e) {
            log.trace("Cache circuit open: '{}' is not stored", key);
        } catch (RuntimeException e) {
            degrade("put", key, e);
        }
    }

    @Override
    public void evict(String key) {
        if (isLocal(key)) {
            localFallback.evict(key);
        }
        try {
            circuit.execute(() -> {
                remote.evict(key);
                return null;
            });
        } catch (CallNotPermittedException e) {
            log.trace("Cache circuit open: '{}' is not invalidated", key);
        } catch (RuntimeException e) {
            // The most awkward case: a lost invalidation leaves a stale entry
            // until it expires. That is why every invalidatable key also has
            // a short TTL, which bounds the damage to that window.
            degrade("evict", key, e);
        }
    }

    @Override
    public OptionalLong estimatedSize() {
        return localFallback != null ? localFallback.estimatedSize() : OptionalLong.empty();
    }

    private boolean isLocal(String key) {
        return localFallback != null && localPrefix != null && key != null && key.startsWith(localPrefix);
    }

    private boolean hasLocal(String key) {
        return isLocal(key) && localFallback.get(key).isPresent();
    }

    private Optional<String> fromLocal(String operation, String key) {
        if (!isLocal(key)) {
            return Optional.empty();
        }
        Optional<String> value = localFallback.get(key);
        if (value.isPresent()) {
            log.atTrace()
                    .addKeyValue(LogFields.EVENT, "cache.local_hit")
                    .addKeyValue(LogFields.OPERATION, operation)
                    .addKeyValue(LogFields.KEY, LogSanitizer.sanitize(key, 64))
                    .log("Degraded cache: served from memory");
        }
        return value;
    }

    private Map<String, String> localAll(Collection<String> keys) {
        if (localFallback == null) {
            return Map.of();
        }
        Map<String, String> found = new LinkedHashMap<>();
        for (String key : keys) {
            if (isLocal(key)) {
                localFallback.get(key).ifPresent(value -> found.put(key, value));
            }
        }
        return found;
    }

    private void degrade(String operation, String key, RuntimeException e) {
        // The metric always; the line, once per request.
        onFailure.accept(operation);
        if (Boolean.TRUE.equals(WARNED.get())) {
            log.atTrace()
                    .addKeyValue(LogFields.EVENT, LogFields.CACHE_DEGRADED)
                    .addKeyValue(LogFields.OPERATION, operation)
                    .addKeyValue(LogFields.KEY, LogSanitizer.sanitize(key, 64))
                    .log("The cache did not respond: continuing against the source");
            return;
        }
        WARNED.set(Boolean.TRUE);
        log.atWarn()
                .addKeyValue(LogFields.EVENT, LogFields.CACHE_DEGRADED)
                .addKeyValue(LogFields.OPERATION, operation)
                .addKeyValue(LogFields.KEY, LogSanitizer.sanitize(key, 64))
                .addKeyValue(LogFields.EXCEPTION_CLASS, Throwables.rootClassOf(e))
                .addKeyValue(LogFields.REASON, Throwables.reasonOf(e))
                .log("The cache did not respond: continuing against the source");
    }

    /**
     * Re-arms the warning for the next request.
     *
     * <p>{@code DegradationHeaderFilter} calls it in its {@code finally}, which
     * is the same place where the degradation mark is cleared and for the same
     * reason: with a thread pool, a state that survives the request lies to the
     * next one; here, by silencing a warning that was due.
     */
    public static void resetWarningScope() {
        WARNED.remove();
    }
}
