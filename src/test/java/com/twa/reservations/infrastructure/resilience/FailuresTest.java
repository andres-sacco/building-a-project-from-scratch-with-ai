package com.twa.reservations.infrastructure.resilience;

import static org.assertj.core.api.Assertions.assertThat;

import com.twa.reservations.application.exception.AirportCatalogIntegrationException;
import com.twa.reservations.application.exception.AirportCatalogThrottledException;
import com.twa.reservations.application.exception.AirportCatalogUnavailableException;
import com.twa.reservations.application.exception.EventPublishException;
import com.twa.reservations.application.exception.EventPublisherUnavailableException;
import com.twa.reservations.application.exception.EventRoutingException;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;

/**
 * The design's failure classification table, turned into assertions.
 *
 * <p>This test exists because the classification was <strong>duplicated</strong>:
 * the retry's per-type {@code catch} and the HTTP client's response
 * classification each said their own thing, and the day they fell out of sync
 * the symptom (a circuit that counts what the retry ignores) would not show
 * until the incident. Now there is a single place and this test is its
 * contract.
 */
@DisplayName("Failure classification")
class FailuresTest {

    @Nested
    @DisplayName("api-catalog")
    class Catalog {

        @Test
        @DisplayName("5xx, timeout and connection refused: they count and are retried")
        void transientFailuresCountAndRetry() {
            FailureClassification classification = Failures.catalog(new AirportCatalogUnavailableException("503"));

            assertThat(classification.countsForCircuit()).isTrue();
            assertThat(classification.retryable()).isTrue();
        }

        @Test
        @DisplayName("429: counts but is NOT retried")
        void throttlingCountsButDoesNotRetry() {
            // The two axes do not match, and this is the row that proves it:
            // the provider is explicitly asking us to slow down, so retrying
            // makes it worse; and counting it is what makes the circuit open
            // and actually stop the traffic.
            FailureClassification classification = Failures.catalog(new AirportCatalogThrottledException("429"));

            assertThat(classification.countsForCircuit()).isTrue();
            assertThat(classification.retryable()).isFalse();
        }

        @Test
        @DisplayName("401, expired credential, body outside the contract: neither counts nor is retried")
        void permanentFailuresNeitherCountNorRetry() {
            // An open circuit WOULD HIDE this failure behind a generic 503 and
            // delay the diagnosis of the only case no automatic mechanism
            // solves.
            FailureClassification classification = Failures.catalog(new AirportCatalogIntegrationException("401"));

            assertThat(classification.kind()).isEqualTo(FailureKind.PERMANENT);
            assertThat(classification.countsForCircuit()).isFalse();
            assertThat(classification.retryable()).isFalse();
        }

        @Test
        @DisplayName("the circuit's own rejection does not count: it does not measure itself")
        void theCircuitDoesNotCountItsOwnRejections() {
            FailureClassification classification = Failures.catalog(
                    CallNotPermittedException.createCallNotPermittedException(CircuitBreaker.ofDefaults("x")));

            assertThat(classification.kind()).isEqualTo(FailureKind.SHED);
            assertThat(classification.retryable()).isFalse();
        }

        @Test
        @DisplayName(
                "full bulkhead: counts (our own saturation is a symptom of someone else's slowness) and is not retried")
        void bulkheadFullCountsAndDoesNotRetry() {
            FailureClassification classification = Failures.catalog(
                    BulkheadFullException.createBulkheadFullException(Bulkhead.of("x", BulkheadConfig.ofDefaults())));

            assertThat(classification.countsForCircuit()).isTrue();
            assertThat(classification.retryable()).isFalse();
        }

        @Test
        @DisplayName("a bug of ours does not open the circuit: it would hide it")
        void ourOwnBugsNeverOpenTheCircuit() {
            assertThat(Failures.catalog(new IllegalArgumentException("empty code"))
                            .countsForCircuit())
                    .isFalse();
        }
    }

    @Nested
    @DisplayName("Redis")
    class Cache {

        @Test
        @DisplayName("any Lettuce error counts, and nothing is retried")
        void everyLettuceFailureCounts() {
            FailureClassification classification = Failures.cache(new RedisConnectionFailureException("down"));

            assertThat(classification.countsForCircuit()).isTrue();
            // The "retry" of a cache is going to the origin, which is what
            // happens anyway on a miss.
            assertThat(classification.retryable()).isFalse();
        }

        @Test
        @DisplayName("a null key is our fault, not Redis's")
        void ourOwnMistakesArePermanent() {
            assertThat(Failures.cache(new IllegalArgumentException("null key")).countsForCircuit())
                    .isFalse();
        }
    }

    @Nested
    @DisplayName("RabbitMQ")
    class Broker {

        @Test
        @DisplayName("nack, a confirm that never arrives and AmqpException count")
        void brokerProblemsCount() {
            assertThat(Failures.broker(new EventPublishException("not confirmed"))
                            .countsForCircuit())
                    .isTrue();
        }

        @Test
        @DisplayName("a message returned for lack of a binding does NOT count")
        void aReturnedMessageNeverOpensTheCircuit() {
            // It is a topology error of ours. Opening the circuit over an
            // orphan routing key would stop the delivery of ALL the other
            // events, which were going out fine: the circuit would introduce
            // the failure mode it came to prevent.
            assertThat(Failures.broker(new EventRoutingException("no binding")).countsForCircuit())
                    .isFalse();
        }

        @Test
        @DisplayName("the circuit's own rejection does not count")
        void theCircuitDoesNotCountItsOwnRejections() {
            assertThat(Failures.broker(new EventPublisherUnavailableException("circuit open"))
                            .kind())
                    .isEqualTo(FailureKind.SHED);
        }

        @Test
        @DisplayName("a payload that does not serialize is permanent: it goes to the dead letter on the first attempt")
        void aSerializationFailureIsPermanent() {
            assertThat(Failures.broker(new IllegalStateException("invalid payload"))
                            .kind())
                    .isEqualTo(FailureKind.PERMANENT);
        }

        @Test
        @DisplayName("nothing is retried in-process: the outbox IS the retry")
        void nothingIsRetriedInProcess() {
            assertThat(Failures.broker(new EventPublishException("not confirmed"))
                            .retryable())
                    .isFalse();
            assertThat(Failures.broker(new EventRoutingException("no binding")).retryable())
                    .isFalse();
        }
    }
}
