package com.twa.reservations.infrastructure.adapter.out.airport;

import com.twa.reservations.application.exception.AirportCatalogIntegrationException;
import com.twa.reservations.infrastructure.adapter.out.airport.catalog.CatalogDeadline;
import com.twa.reservations.infrastructure.logging.LogFields;
import io.micrometer.context.ContextSnapshot;
import io.micrometer.context.ContextSnapshotFactory;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The request latency ceiling, and the piece that makes it possible.
 *
 * <p>The problem it solves is one of shape, not of numbers: while cities were
 * resolved <strong>serially</strong>, the worst case of an itinerary was the
 * sum of the worst case of each one. The contract allows ten legs, which
 * chained together are <strong>eleven different cities</strong>, so with the
 * catalog hanging a {@code POST} took around ninety seconds, more than the
 * 25 s {@code graceful shutdown} and more than the cutoff of any proxy. No
 * timeout tuning fixes that; the serial chain has to become a fan-out.
 *
 * <p>Two mechanisms, and both are needed:
 *
 * <ol>
 *   <li><strong>Fan-out over virtual threads.</strong> Eleven cities go from
 *       costing the sum to costing the slowest one. Virtual threads are the
 *       reason this is free: there is no pool to size, and the bulkhead (which
 *       is further down) is what keeps the parallelism from becoming an
 *       avalanche against the provider.</li>
 *   <li><strong>A single deadline for the itinerary.</strong> Not one per
 *       city: the budget belongs to the request. Whatever has not answered when
 *       it runs out is marked as unavailable and follows the normal fallback
 *       path. A city is never accepted without validation to save time: that
 *       would change correctness, not latency.</li>
 * </ol>
 *
 * <p>The deadline is also installed <em>inside</em> each task
 * ({@link CatalogDeadline}) so the retry can give up early instead of starting
 * an attempt that is not going to make it in time.
 *
 * <p>An {@link AirportCatalogIntegrationException} from any city is propagated:
 * it is the failure that needs a person and is not covered up with
 * parallelism.
 */
public class BudgetedCityCatalogFanout implements CityResolver {

    private static final Logger log = LoggerFactory.getLogger(BudgetedCityCatalogFanout.class);

    /** Cities left unresolved because the budget ran out. */
    public static final String BUDGET_EXHAUSTED = "reservations.catalog.budget_exhausted";

    /** How long resolving the whole itinerary took. It is what the budget bounds. */
    public static final String FANOUT_DURATION = "reservations.catalog.fanout";

    public static final String BUDGET_REASON = "budget_exhausted";

    private final CityResolver delegate;
    private final Duration budget;
    private final Clock clock;
    private final Counter budgetExhausted;
    private final Timer fanout;

    public BudgetedCityCatalogFanout(CityResolver delegate, Duration budget, Clock clock, MeterRegistry registry) {
        this.delegate = Objects.requireNonNull(delegate, "Delegate is required");
        this.budget = Objects.requireNonNull(budget, "Budget is required");
        if (budget.isNegative() || budget.isZero()) {
            throw new IllegalArgumentException("The itinerary budget must be positive");
        }
        this.clock = Objects.requireNonNull(clock, "Clock is required");
        Objects.requireNonNull(registry, "Meter registry is required");
        this.budgetExhausted = Counter.builder(BUDGET_EXHAUSTED)
                .description("Cities left unresolved because the itinerary budget expired")
                .register(registry);
        this.fanout = Timer.builder(FANOUT_DURATION)
                .description("Time to resolve all the cities of an itinerary against the source")
                .register(registry);
    }

    @Override
    public Map<String, CityResolution> resolve(Collection<String> codes) {
        Map<String, CityResolution> resolutions = new LinkedHashMap<>();
        if (codes.isEmpty()) {
            return resolutions;
        }

        Instant startedAt = clock.instant();
        Instant deadline = startedAt.plus(budget);
        List<String> pending = List.copyOf(codes);

        // One executor per invocation: with virtual threads creating one costs
        // as much as an allocation, and this way the tasks of this request
        // share no state with any other.
        //
        // It does NOT go in a try-with-resources: close() waits for all the
        // tasks to finish, and that would make the budget decorative (the
        // request would be left waiting exactly for the city we decided to
        // abandon). It is closed with shutdown(), which does not block: the
        // orphan tasks finish on their own within their own read timeout and
        // the executor is released afterwards, without anyone waiting for them.
        ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
        try {
            // The Logback MDC is a NON-inheritable ThreadLocal, and
            // `supplyAsync(..., workers)` carries nothing: until now, the
            // fourteen lines the catalog writes for a degraded POST went out
            // without a correlationId. They are exactly the ones you go looking
            // for when a POST comes out degraded, so the id was missing exactly
            // where it is needed most (finding 11).
            //
            // `captureAll()` is taken ONCE on the calling thread and `wrap()`
            // restores it in each task and clears it at the end. The same wrap
            // fixes both things: the MDC and the parent of the client span.
            ContextSnapshot snapshot = ContextSnapshotFactory.builder().build().captureAll();
            List<CompletableFuture<Map.Entry<String, CityResolution>>> futures = new ArrayList<>(pending.size());
            for (String code : pending) {
                futures.add(CompletableFuture.supplyAsync(
                        () -> {
                            // `setThreadLocals()` restores the context captured on the
                            // calling thread (the MDC among others) and the
                            // try-with-resources undoes it at the end. Without the close,
                            // the virtual thread would keep this request's correlationId
                            // stuck to it, and the executor reuses them.
                            try (ContextSnapshot.Scope ignored = snapshot.setThreadLocals()) {
                                return Map.entry(
                                        code,
                                        CatalogDeadline.within(
                                                deadline,
                                                () -> delegate.resolve(List.of(code))
                                                        .getOrDefault(code, CityResolution.absent())));
                            }
                        },
                        workers));
            }

            int outOfBudget = 0;
            for (CompletableFuture<Map.Entry<String, CityResolution>> future : futures) {
                long left = Duration.between(clock.instant(), deadline).toMillis();
                try {
                    Map.Entry<String, CityResolution> entry = future.get(Math.max(0, left), TimeUnit.MILLISECONDS);
                    resolutions.put(entry.getKey(), entry.getValue());
                } catch (TimeoutException e) {
                    outOfBudget++;
                    future.cancel(true);
                } catch (ExecutionException e) {
                    throw unwrap(e);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    future.cancel(true);
                    outOfBudget++;
                }
            }

            if (outOfBudget > 0) {
                budgetExhausted.increment(outOfBudget);
                log.atWarn()
                        .addKeyValue(LogFields.EVENT, LogFields.CATALOG_FANOUT)
                        .addKeyValue(LogFields.DEPENDENCY, CachingAirportCatalog.DEPENDENCY)
                        .addKeyValue(LogFields.OUTCOME, "budget_exhausted")
                        .addKeyValue("catalog.budget_ms", budget.toMillis())
                        .addKeyValue("catalog.out_of_budget", outOfBudget)
                        .addKeyValue("catalog.cities", pending.size())
                        .log("Itinerary budget exhausted: some cities were left unresolved");
            }
            // The ones that did not answer go into the fallback like any other
            // unavailable city: we set the cutoff ourselves, so it does NOT
            // count for the circuit (it would mix our latency policy with the
            // provider's health).
            for (String code : pending) {
                resolutions.putIfAbsent(code, CityResolution.unavailable(BUDGET_REASON));
            }
        } finally {
            workers.shutdown();
            fanout.record(Duration.between(startedAt, clock.instant()));
        }
        return resolutions;
    }

    private static RuntimeException unwrap(ExecutionException e) {
        Throwable cause = e.getCause();
        if (cause instanceof RuntimeException runtime) {
            return runtime;
        }
        if (cause instanceof Error error) {
            throw error;
        }
        return new IllegalStateException("Unexpected failure while resolving the itinerary", cause);
    }
}
