package com.twa.reservations.infrastructure.adapter.out.airport.catalog;

import com.twa.reservations.application.exception.AirportCatalogUnavailableException;
import com.twa.reservations.infrastructure.adapter.out.airport.CachingAirportCatalog;
import com.twa.reservations.infrastructure.logging.LogFields;
import com.twa.reservations.infrastructure.logging.Throwables;
import com.twa.reservations.infrastructure.resilience.FailureClassification;
import com.twa.reservations.infrastructure.resilience.Failures;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Retries {@code GET /city/{code}} when the failure is transient.
 *
 * <p>Only this call is retried, and only because it is an <strong>idempotent
 * read</strong>: repeating it cannot duplicate or change anything. No write in
 * the system is retried. The only accepted repetition of a {@code POST} is the
 * one the client makes with the same {@code Idempotency-Key}, and the lookup by
 * that key before inserting handles it.
 *
 * <p>Three things set it apart from the previous version, and all three are
 * audit findings:
 *
 * <ol>
 *   <li><strong>{@link Failures} decides what is retried</strong>, not a
 *       {@code catch} by type. Before, there was a copy here of the
 *       classification the HTTP client already did, and {@code 429} fell on
 *       the wrong side: it was retried, which means disobeying the provider
 *       that just asked us to slow down.</li>
 *   <li><strong>Two attempts and not three.</strong> The first retry recovers
 *       the micro-outage, which is 90 % of transient network failures. The
 *       third costs 1.2 s more in the worst case and only helps if the
 *       provider goes down and recovers in less than 400 ms.</li>
 *   <li><strong>Budget aware.</strong> Before sleeping it asks whether what is
 *       left of the itinerary budget is enough for the wait plus a full
 *       attempt. If it is not, it gives up: the retry would arrive too late for
 *       this request and would only take time away from the remaining
 *       cities.</li>
 * </ol>
 *
 * <p>The backoff is exponential with a ceiling and with jitter over the upper
 * half of the computed value: it desynchronizes N instances without making the
 * worst case unpredictable, which is what the budget needs to be computable.
 *
 * <p>The {@code Sleeper} is injectable: tests verify how long it would have
 * waited without waiting.
 */
public class RetryingCityCatalogClient implements CityCatalogClient {

    private static final Logger log = LoggerFactory.getLogger(RetryingCityCatalogClient.class);

    /**
     * Retries, with the result as a tag. Without this the policy cannot be
     * audited.
     *
     * <p>The tag is {@code result} and not {@code outcome}, and §4.1 of the
     * design said this counter had none: the code was right and the table was
     * wrong (finding 17). What keeps the two from drifting apart again is
     * {@code MetricsCatalogTest}, which checks the exact set of keys of each
     * meter against a table written in the test.
     */
    public static final String RETRIES = "reservations.catalog.retries";

    /**
     * The value of {@code dependency} in the log.
     *
     * <p>It is taken from {@code CachingAirportCatalog} and not written by hand:
     * it is the same name that shows up in the {@code X-Degraded} header and in
     * the tags of {@code reservations.degraded.*} and
     * {@code reservations.requests.degraded}. Two names for the same dependency
     * break the link between the panel and the log, which is exactly what the
     * schema is meant to enable. And that is what happened: the design example
     * said {@code api-catalog} and the code was already publishing
     * {@code airport-catalog}.
     */
    private static final String DEPENDENCY = CachingAirportCatalog.DEPENDENCY;

    private final CityCatalogClient delegate;
    private final Retry retry;
    private final Sleeper sleeper;
    private final Duration attemptCost;
    private final Clock clock;
    private final Counter attempted;
    private final Counter recovered;
    private final Counter exhausted;
    private final Counter skippedByBudget;

    public RetryingCityCatalogClient(
            CityCatalogClient delegate,
            Retry retry,
            Sleeper sleeper,
            Duration attemptCost,
            Clock clock,
            MeterRegistry registry) {
        this.delegate = Objects.requireNonNull(delegate, "Delegate is required");
        this.retry = Objects.requireNonNull(retry, "Retry policy is required");
        this.sleeper = Objects.requireNonNull(sleeper, "Sleeper is required");
        this.attemptCost = Objects.requireNonNull(attemptCost, "Attempt cost is required");
        this.clock = Objects.requireNonNull(clock, "Clock is required");
        Objects.requireNonNull(registry, "Meter registry is required");

        this.attempted = counter(registry, "attempted", "Retries fired against the catalog");
        this.recovered = counter(registry, "recovered", "Retries that resolved the query");
        this.exhausted = counter(registry, "exhausted", "Resolutions that used up all the attempts");
        this.skippedByBudget =
                counter(registry, "skipped_by_budget", "Retries NOT fired because the itinerary budget was not enough");
    }

    /**
     * Without a budget or metrics: it is the one the decorator tests use, and
     * any path where there is no itinerary to deduct time from.
     */
    public RetryingCityCatalogClient(CityCatalogClient delegate, Retry retry, Sleeper sleeper) {
        this(delegate, retry, sleeper, Duration.ZERO, Clock.systemUTC(), new SimpleMeterRegistry());
    }

    public RetryingCityCatalogClient(CityCatalogClient delegate, Retry retry) {
        this(delegate, retry, Sleeper.real());
    }

    private static Counter counter(MeterRegistry registry, String result, String description) {
        return Counter.builder(RETRIES)
                .tags(Tags.of("result", result))
                .description(description)
                .register(registry);
    }

    @Override
    public Optional<CatalogCity> findByCode(String code) {
        RuntimeException last = null;
        boolean retried = false;

        for (int attempt = 1; attempt <= retry.maxAttempts(); attempt++) {
            try {
                Optional<CatalogCity> city = delegate.findByCode(code);
                if (retried) {
                    recovered.increment();
                }
                return city;
            } catch (RuntimeException e) {
                FailureClassification classification = Failures.catalog(e);
                if (!classification.retryable()) {
                    // 429, expired credential, full bulkhead, open circuit:
                    // insisting does not change the result, or makes it worse.
                    throw e;
                }
                last = e;
                if (attempt == retry.maxAttempts()) {
                    break;
                }

                Duration wait = retry.backoffFor(attempt);
                if (!CatalogDeadline.allows(wait.plus(attemptCost), clock)) {
                    skippedByBudget.increment();
                    log.atWarn()
                            .addKeyValue(LogFields.EVENT, LogFields.CATALOG_RETRY)
                            .addKeyValue(LogFields.DEPENDENCY, DEPENDENCY)
                            .addKeyValue(LogFields.CITY_CODE, code)
                            .addKeyValue(LogFields.ATTEMPT, attempt)
                            .addKeyValue(LogFields.OUTCOME, "skipped_by_budget")
                            .addKeyValue("required_ms", wait.plus(attemptCost).toMillis())
                            .log("No itinerary budget left for another attempt: falling back");
                    break;
                }

                attempted.increment();
                retried = true;
                log.atWarn()
                        .addKeyValue(LogFields.EVENT, LogFields.CATALOG_RETRY)
                        .addKeyValue(LogFields.DEPENDENCY, DEPENDENCY)
                        .addKeyValue(LogFields.CITY_CODE, code)
                        .addKeyValue(LogFields.ATTEMPT, attempt)
                        .addKeyValue(LogFields.MAX_ATTEMPTS, retry.maxAttempts())
                        .addKeyValue(LogFields.BACKOFF_MS, wait.toMillis())
                        .addKeyValue(LogFields.OUTCOME, "retrying")
                        .addKeyValue(LogFields.EXCEPTION_CLASS, Throwables.rootClassOf(e))
                        .addKeyValue(LogFields.REASON, Throwables.reasonOf(e))
                        .log("The catalog did not respond: retrying");
                if (!sleeper.sleep(wait)) {
                    // The thread was interrupted: stop here instead of keeping
                    // busy on a request nobody is waiting for anymore.
                    log.atWarn()
                            .addKeyValue(LogFields.EVENT, LogFields.CATALOG_RETRY)
                            .addKeyValue(LogFields.DEPENDENCY, DEPENDENCY)
                            .addKeyValue(LogFields.CITY_CODE, code)
                            .addKeyValue(LogFields.ATTEMPT, attempt)
                            .addKeyValue(LogFields.OUTCOME, "interrupted")
                            .log("Retry interrupted: returning the last failure");
                    break;
                }
            }
        }

        exhausted.increment();
        log.atWarn()
                .addKeyValue(LogFields.EVENT, LogFields.CATALOG_RETRY)
                .addKeyValue(LogFields.DEPENDENCY, DEPENDENCY)
                .addKeyValue(LogFields.CITY_CODE, code)
                .addKeyValue(LogFields.MAX_ATTEMPTS, retry.maxAttempts())
                .addKeyValue(LogFields.OUTCOME, "exhausted")
                .addKeyValue(LogFields.EXCEPTION_CLASS, Throwables.rootClassOf(last))
                .addKeyValue(LogFields.REASON, Throwables.reasonOf(last))
                .log("The catalog did not respond after all the attempts");
        throw new AirportCatalogUnavailableException(
                "The catalog did not respond for '%s' after %d attempts".formatted(code, retry.maxAttempts()), last);
    }

    /**
     * Retry policy. The backoff grows by powers of two up to the ceiling, and
     * the jitter is drawn over the upper half of the computed value: the worst
     * case is still the ceiling (which is what the budget needs) and the best
     * case does not drop so low as to retry almost hot.
     */
    public record Retry(int maxAttempts, Duration initialBackoff, Duration maxBackoff) {

        private static final int MULTIPLIER = 2;

        public Retry {
            if (maxAttempts < 1) {
                throw new IllegalArgumentException("There must be at least one attempt");
            }
            requirePositive(initialBackoff, "The initial backoff");
            requirePositive(maxBackoff, "The maximum backoff");
            if (maxBackoff.compareTo(initialBackoff) < 0) {
                throw new IllegalArgumentException("The maximum backoff cannot be less than the initial one");
            }
        }

        public static Retry disabled() {
            return new Retry(1, Duration.ofMillis(1), Duration.ofMillis(1));
        }

        /** The worst case of this policy: all the waits at their ceiling. */
        public Duration worstCaseBackoff() {
            Duration total = Duration.ZERO;
            for (int attempt = 1; attempt < maxAttempts; attempt++) {
                long millis = initialBackoff.toMillis();
                for (int i = 1; i < attempt && millis < maxBackoff.toMillis(); i++) {
                    millis *= MULTIPLIER;
                }
                total = total.plusMillis(Math.min(millis, maxBackoff.toMillis()));
            }
            return total;
        }

        Duration backoffFor(int attempt) {
            long millis = initialBackoff.toMillis();
            for (int i = 1; i < attempt && millis < maxBackoff.toMillis(); i++) {
                millis *= MULTIPLIER;
            }
            long capped = Math.min(millis, maxBackoff.toMillis());
            long half = Math.max(1L, capped / 2);
            return Duration.ofMillis(half + ThreadLocalRandom.current().nextLong(half + 1));
        }

        private static void requirePositive(Duration value, String what) {
            Objects.requireNonNull(value, what + " is required");
            if (value.isNegative() || value.isZero()) {
                throw new IllegalArgumentException(what + " must be positive");
            }
        }
    }

    /** The wait between attempts, injectable so the tests do not sleep. */
    @FunctionalInterface
    public interface Sleeper {

        /** @return {@code false} if the thread was interrupted while waiting */
        boolean sleep(Duration duration);

        static Sleeper real() {
            return duration -> {
                try {
                    Thread.sleep(duration);
                    return true;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            };
        }
    }
}
