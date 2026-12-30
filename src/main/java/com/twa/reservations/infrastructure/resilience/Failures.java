package com.twa.reservations.infrastructure.resilience;

import com.twa.reservations.application.exception.AirportCatalogIntegrationException;
import com.twa.reservations.application.exception.AirportCatalogThrottledException;
import com.twa.reservations.application.exception.AirportCatalogUnavailableException;
import com.twa.reservations.application.exception.EventPublishException;
import com.twa.reservations.application.exception.EventPublisherUnavailableException;
import com.twa.reservations.application.exception.EventRoutingException;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import java.util.function.Predicate;

/**
 * The <strong>only</strong> place where it is decided whether an exception is
 * transient, permanent or a rejection of our own.
 *
 * <p>It exists because before this step the same decision was written twice:
 * the retry's {@code catch (AirportCatalogUnavailableException)} and the
 * classification of the response in {@code RestCityCatalogClient}. Two copies
 * of a rule that has to hold for both is a copy that is going to drift, and
 * the symptom (a circuit that counts what the retry ignores) is one of those
 * that are not seen until the incident.
 *
 * <p>Now there is one method per dependency, each with the table from section
 * 4 of the design translated into code, and the circuit and the retry both
 * consume the same result: the circuit through
 * {@link #countsFor(java.util.function.Function)} as the
 * {@code recordException} predicate, the retry by asking
 * {@link FailureClassification#retryable()}.
 *
 * <p>It lives in infrastructure, like all of resilience: it knows the
 * application's exceptions (which are part of the ports' contract) and the
 * library's, but nobody on the inside knows about it.
 */
public final class Failures {

    private Failures() {}

    // -----------------------------------------------------------------
    // api-catalog
    // -----------------------------------------------------------------

    /**
     * City catalog. The {@code 404} and the {@code 200} without a body do not
     * appear here: they are not exceptions, they are business answers ("that
     * city does not exist") and the provider is healthy. Counting them would
     * open the circuit on a burst of mistyped codes, right when everything
     * works.
     */
    public static FailureClassification catalog(Throwable error) {
        if (error instanceof CallNotPermittedException) {
            // The circuit does not count its own rejections.
            return FailureClassification.SHED;
        }
        if (error instanceof BulkheadFullException) {
            // "There are already too many of our calls in flight against the
            // provider": our own saturation is a symptom of their slowness,
            // so it counts. Retrying is pushing a closed door.
            return FailureClassification.TRANSIENT_NOT_RETRYABLE;
        }
        if (error instanceof AirportCatalogThrottledException) {
            return FailureClassification.TRANSIENT_NOT_RETRYABLE;
        }
        if (error instanceof AirportCatalogUnavailableException) {
            // 5xx, read timeout, connect timeout, connection refused.
            return FailureClassification.TRANSIENT_RETRYABLE;
        }
        if (error instanceof AirportCatalogIntegrationException) {
            // 401/403, expired credential, unreadable body or body without 'code'.
            return FailureClassification.PERMANENT;
        }
        // IllegalArgumentException and any other: it is a bug of ours. A
        // circuit that opens because of our own bug hides the bug.
        return FailureClassification.PERMANENT;
    }

    // -----------------------------------------------------------------
    // Redis
    // -----------------------------------------------------------------

    /**
     * Distributed cache. Any Lettuce {@code RuntimeException} (command
     * timeout, connection failure) is transient and counts: the Redis circuit
     * exists only to stop paying 200 ms per operation when we already know it
     * is not there.
     *
     * <p>It is never retryable: the "retry" of a cache is going to the source,
     * which is what happens anyway on a miss.
     */
    public static FailureClassification cache(Throwable error) {
        if (error instanceof CallNotPermittedException) {
            return FailureClassification.SHED;
        }
        if (error instanceof IllegalArgumentException || error instanceof NullPointerException) {
            // Null key, null value: ours.
            return FailureClassification.PERMANENT;
        }
        return FailureClassification.TRANSIENT_NOT_RETRYABLE;
    }

    // -----------------------------------------------------------------
    // RabbitMQ
    // -----------------------------------------------------------------

    /**
     * Publication to the broker. No failure is retryable in process: the
     * outbox <em>is</em> the retry, durable and with its own policy, and
     * duplicating it inside the publisher would hold the relay's thread.
     */
    public static FailureClassification broker(Throwable error) {
        if (error instanceof CallNotPermittedException || error instanceof EventPublisherUnavailableException) {
            return FailureClassification.SHED;
        }
        if (error instanceof EventRoutingException) {
            // Returned message: a binding is missing. It is our topology, and
            // opening the circuit because of an orphan routing key would stop
            // the delivery of all the other events, which were going out
            // fine.
            return FailureClassification.PERMANENT;
        }
        if (error instanceof EventPublishException) {
            // nack, confirm that never arrives, AmqpException: broker side.
            return FailureClassification.TRANSIENT_NOT_RETRYABLE;
        }
        // IllegalStateException from the serializer and any other: permanent
        // and ours. It goes to the producer's dead letter on the first
        // attempt.
        return FailureClassification.PERMANENT;
    }

    // -----------------------------------------------------------------
    // Use from the circuit configuration
    // -----------------------------------------------------------------

    /**
     * Turns a classifier into the {@code recordException} predicate of a
     * {@code CircuitBreakerConfig}. It is the point where the design's table
     * plugs into the library, and the one that guarantees that the circuit
     * cannot count something different from what the retry retries.
     */
    public static Predicate<Throwable> countsFor(
            java.util.function.Function<Throwable, FailureClassification> classifier) {
        return error -> classifier.apply(error).countsForCircuit();
    }
}
