package com.twa.reservations.infrastructure.adapter.out.airport.catalog;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;

/**
 * The itinerary time budget, visible from inside the chain.
 *
 * <p>The fan-out sets the ceiling, since it is the one that knows the whole
 * itinerary. But the one that has to <em>obey</em> it at a fine grain is the
 * retry, two layers below: without this, a second attempt started at 1.5 s
 * into the 1.6 s budget is launched anyway and blows through the request
 * ceiling. With this, the retry asks "is there time left for a full attempt?"
 * and, if there is not, it gives up early. That is the first cut in the list
 * of what gets sacrificed when the budget is not enough, and the one that does
 * not change the result.
 *
 * <p>It is propagated through a {@link ThreadLocal} and not as a parameter
 * because it would cross four signatures ({@code CityCatalogClient} included,
 * which is the interface the HTTP client tests use) just to carry data that
 * belongs to the request and not to the call. The fan-out installs it
 * <em>inside</em> each task, so each virtual thread sees the same deadline and
 * none inherits it by accident.
 *
 * <p>With no budget installed there is no cut: the paths that do not go
 * through the fan-out (a client test, a standalone call) behave as before.
 */
public final class CatalogDeadline {

    private static final ThreadLocal<Instant> DEADLINE = new ThreadLocal<>();

    private CatalogDeadline() {}

    /** Runs {@code body} with the deadline installed, and removes it on exit. */
    public static <T> T within(Instant deadline, Supplier<T> body) {
        Instant previous = DEADLINE.get();
        DEADLINE.set(deadline);
        try {
            return body.get();
        } finally {
            if (previous == null) {
                DEADLINE.remove();
            } else {
                DEADLINE.set(previous);
            }
        }
    }

    /** How much is left, or {@code null} if no budget is installed. */
    public static Duration remaining(Clock clock) {
        Instant deadline = DEADLINE.get();
        return deadline == null ? null : Duration.between(clock.instant(), deadline);
    }

    /**
     * Is the remaining budget enough to spend {@code cost}?
     *
     * <p>With no budget installed, always yes: the cut is a policy of the
     * request, not of the client.
     */
    public static boolean allows(Duration cost, Clock clock) {
        Duration remaining = remaining(clock);
        return remaining == null || remaining.compareTo(cost) >= 0;
    }

    public static boolean exhausted(Clock clock) {
        Duration remaining = remaining(clock);
        return remaining != null && (remaining.isNegative() || remaining.isZero());
    }
}
