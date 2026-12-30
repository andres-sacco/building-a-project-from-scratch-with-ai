package com.twa.reservations.infrastructure.resilience;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Marks, during a request, which dependencies responded degraded.
 *
 * <p>It is what turns "we served stale data" into something auditable from
 * the outside: the edge filter reads these marks and emits the
 * {@code X-Degraded} header. Without it, a fallback that serves stale data
 * without saying so is indistinguishable from a healthy system, and that is
 * exactly why nobody finds out about a provider outage until someone
 * complains.
 *
 * <p>The storage is a {@link ThreadLocal} and not a {@code ScopedValue} nor a
 * request-scoped bean for two practical reasons: the filter that reads it and
 * the decorator that writes it both run on the request thread (the fan-out
 * spreads the work over virtual threads, but <em>collects</em> on the calling
 * thread, which is where the mark is made), and this way the domain and the
 * application still do not know this exists.
 *
 * <p>The filter always clears in a {@code finally}: with a thread pool, a mark
 * that survives the request lies to the next one.
 */
public final class Degradation {

    private static final ThreadLocal<Set<String>> SOURCES = new ThreadLocal<>();
    private static final ThreadLocal<Consumer<Set<String>>> SINK = new ThreadLocal<>();

    private Degradation() {}

    /**
     * Connects a consumer that learns about each mark <strong>at the
     * moment</strong> it happens.
     *
     * <p>Collecting the marks and reading them at the end of the request is
     * not enough: by the time the filter gets control back, the response may
     * already be committed and a header written there goes nowhere. The
     * header is written when the degradation happens, which is before the
     * controller starts serializing.
     */
    public static void bind(Consumer<Set<String>> sink) {
        SINK.set(sink);
    }

    /** Records that {@code source} responded degraded in this request. */
    public static void mark(String source) {
        if (source == null || source.isBlank()) {
            return;
        }
        Set<String> sources = SOURCES.get();
        if (sources == null) {
            sources = new LinkedHashSet<>(2);
            SOURCES.set(sources);
        }
        if (!sources.add(source)) {
            return;
        }
        Consumer<Set<String>> sink = SINK.get();
        if (sink != null) {
            sink.accept(Set.copyOf(sources));
        }
    }

    /** The degraded dependencies of this request, in order of appearance. */
    public static Set<String> sources() {
        Set<String> sources = SOURCES.get();
        return sources == null ? Set.of() : Set.copyOf(sources);
    }

    public static void clear() {
        SOURCES.remove();
        SINK.remove();
    }
}
