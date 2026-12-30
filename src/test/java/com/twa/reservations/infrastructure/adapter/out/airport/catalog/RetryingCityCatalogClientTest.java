package com.twa.reservations.infrastructure.adapter.out.airport.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.twa.reservations.application.exception.AirportCatalogIntegrationException;
import com.twa.reservations.application.exception.AirportCatalogThrottledException;
import com.twa.reservations.application.exception.AirportCatalogUnavailableException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("RetryingCityCatalogClient")
class RetryingCityCatalogClientTest {

    private static final RetryingCityCatalogClient.Retry RETRY =
            new RetryingCityCatalogClient.Retry(3, Duration.ofMillis(100), Duration.ofMillis(500));

    private static final CatalogCity BUENOS_AIRES = new CatalogCity("BUE", "Buenos Aires");

    @Mock
    private CityCatalogClient delegate;

    /** Records the waits instead of sleeping them: the test verifies the policy, not the clock. */
    private List<Duration> waits;

    private RetryingCityCatalogClient client;

    @BeforeEach
    void setUp() {
        waits = new ArrayList<>();
        client = new RetryingCityCatalogClient(delegate, RETRY, duration -> {
            waits.add(duration);
            return true;
        });
    }

    @Nested
    @DisplayName("What is retried")
    class WhatIsRetried {

        @Test
        @DisplayName("a successful response is not retried")
        void doesNotRetryOnSuccess() {
            when(delegate.findByCode("BUE")).thenReturn(Optional.of(BUENOS_AIRES));

            assertThat(client.findByCode("BUE")).contains(BUENOS_AIRES);

            verify(delegate, times(1)).findByCode("BUE");
            assertThat(waits).isEmpty();
        }

        @Test
        @DisplayName("'the city does not exist' is an answer, not a failure: it is not retried either")
        void doesNotRetryAnEmptyResult() {
            when(delegate.findByCode("ZZZ")).thenReturn(Optional.empty());

            assertThat(client.findByCode("ZZZ")).isEmpty();

            verify(delegate, times(1)).findByCode("ZZZ");
        }

        @Test
        @DisplayName("a transient failure is retried and is resolved on the second attempt")
        void retriesTransientFailures() {
            when(delegate.findByCode("BUE"))
                    .thenThrow(new AirportCatalogUnavailableException("The catalog answered 503"))
                    .thenReturn(Optional.of(BUENOS_AIRES));

            assertThat(client.findByCode("BUE")).contains(BUENOS_AIRES);

            verify(delegate, times(2)).findByCode("BUE");
            assertThat(waits).hasSize(1);
        }

        @Test
        @DisplayName("a broken integration is NOT retried: repeating the same request gives the same 4xx")
        void doesNotRetryIntegrationFailures() {
            when(delegate.findByCode("BUE"))
                    .thenThrow(new AirportCatalogIntegrationException("The catalog rejected the query with 401"));

            assertThatThrownBy(() -> client.findByCode("BUE")).isInstanceOf(AirportCatalogIntegrationException.class);

            // Insisting against an expired credential only adds latency to
            // the user's request and load to the provider.
            verify(delegate, times(1)).findByCode("BUE");
            assertThat(waits).isEmpty();
        }

        @Test
        @DisplayName("once the attempts are exhausted, the failure propagates keeping the cause")
        void givesUpAfterTheLastAttempt() {
            AirportCatalogUnavailableException cause =
                    new AirportCatalogUnavailableException("The catalog answered 503");
            when(delegate.findByCode("BUE")).thenThrow(cause);

            assertThatThrownBy(() -> client.findByCode("BUE"))
                    .isInstanceOf(AirportCatalogUnavailableException.class)
                    .hasMessageContaining("after 3 attempts")
                    .hasCause(cause);

            verify(delegate, times(3)).findByCode("BUE");
            // It waits between attempts, not after the last one: there will be
            // no more insisting, so sleeping would be wasted time.
            assertThat(waits).hasSize(2);
        }

        @Test
        @DisplayName("with maxAttempts=1 it does not retry: that is the previous behavior, selectable by configuration")
        void canBeDisabled() {
            RetryingCityCatalogClient noRetries = new RetryingCityCatalogClient(
                    delegate, RetryingCityCatalogClient.Retry.disabled(), duration -> true);
            when(delegate.findByCode("BUE"))
                    .thenThrow(new AirportCatalogUnavailableException("The catalog answered 503"));

            assertThatThrownBy(() -> noRetries.findByCode("BUE"))
                    .isInstanceOf(AirportCatalogUnavailableException.class);

            verify(delegate, times(1)).findByCode("BUE");
        }

        @Test
        @DisplayName("if the thread is interrupted, it stops instead of continuing to wait")
        void stopsWhenInterrupted() {
            RetryingCityCatalogClient interrupted = new RetryingCityCatalogClient(delegate, RETRY, duration -> false);
            when(delegate.findByCode("BUE"))
                    .thenThrow(new AirportCatalogUnavailableException("The catalog answered 503"));

            assertThatThrownBy(() -> interrupted.findByCode("BUE"))
                    .isInstanceOf(AirportCatalogUnavailableException.class);

            verify(delegate, times(1)).findByCode("BUE");
        }
    }

    @Nested
    @DisplayName("The wait between attempts")
    class Backoff {

        @Test
        @DisplayName("grows: the second retry waits longer than the first")
        void growsExponentially() {
            when(delegate.findByCode("BUE")).thenThrow(new AirportCatalogUnavailableException("503"));
            RetryingCityCatalogClient longRetries = new RetryingCityCatalogClient(
                    delegate,
                    new RetryingCityCatalogClient.Retry(4, Duration.ofMillis(100), Duration.ofSeconds(10)),
                    duration -> {
                        waits.add(duration);
                        return true;
                    });

            assertThatThrownBy(() -> longRetries.findByCode("BUE"))
                    .isInstanceOf(AirportCatalogUnavailableException.class);

            // An immediate retry almost always arrives while the provider is
            // still down: it spends an attempt without gaining anything.
            //
            // The assertion is on the band of each wait and not on the order
            // between them: with jitter, two adjacent bands touch at the edge
            // and an "each one greater than the previous" test would be flaky.
            assertThat(waits).hasSize(3);
            assertThat(waits.get(0)).isBetween(Duration.ofMillis(50), Duration.ofMillis(100));
            assertThat(waits.get(1)).isBetween(Duration.ofMillis(100), Duration.ofMillis(200));
            assertThat(waits.get(2)).isBetween(Duration.ofMillis(200), Duration.ofMillis(400));
        }

        @Test
        @DisplayName("does not go over the configured cap")
        void respectsTheCap() {
            RetryingCityCatalogClient.Retry capped =
                    new RetryingCityCatalogClient.Retry(10, Duration.ofMillis(100), Duration.ofMillis(500));

            for (int attempt = 1; attempt <= 10; attempt++) {
                assertThat(capped.backoffFor(attempt))
                        .as("wait for attempt %d", attempt)
                        .isLessThanOrEqualTo(Duration.ofMillis(500));
            }
        }

        @Test
        @DisplayName("has jitter: two waits for the same attempt are not always equal")
        void appliesJitter() {
            // Without jitter, all instances retry at the same instant against
            // a provider that is already returning 429, and the degradation
            // turns into an outage.
            RetryingCityCatalogClient.Retry retry =
                    new RetryingCityCatalogClient.Retry(5, Duration.ofSeconds(1), Duration.ofSeconds(10));

            List<Duration> sample = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                sample.add(retry.backoffFor(1));
            }

            // Without jitter this would give a single value repeated 100 times.
            // It does not require the 100 to be different —the draw can
            // repeat— but that there is real dispersion.
            assertThat(Set.copyOf(sample)).as("distinct values among 100 draws").hasSizeGreaterThan(10);
            assertThat(sample)
                    .allSatisfy(wait -> assertThat(wait).isBetween(Duration.ofMillis(500), Duration.ofSeconds(1)));
        }
    }

    @Nested
    @DisplayName("The itinerary budget")
    class Budget {

        /** What a full attempt costs: connect 300 ms + read 700 ms. */
        private static final Duration ATTEMPT_COST = Duration.ofSeconds(1);

        @Test
        @DisplayName("does not start a retry that does not fit in what is left of the budget")
        void doesNotRetryWhenTheBudgetIsAlmostGone() {
            when(delegate.findByCode("BUE")).thenThrow(new AirportCatalogUnavailableException("503"));
            Clock clock = Clock.systemUTC();
            RetryingCityCatalogClient budgeted = new RetryingCityCatalogClient(
                    delegate,
                    RETRY,
                    duration -> {
                        waits.add(duration);
                        return true;
                    },
                    ATTEMPT_COST,
                    clock,
                    new SimpleMeterRegistry());

            // 200 ms are left and a full attempt costs 1 s: the retry would
            // arrive too late for this request and would only take time away
            // from the remaining cities.
            Instant deadline = clock.instant().plusMillis(200);
            assertThatThrownBy(() -> CatalogDeadline.within(deadline, () -> budgeted.findByCode("BUE")))
                    .isInstanceOf(AirportCatalogUnavailableException.class);

            verify(delegate, times(1)).findByCode("BUE");
            assertThat(waits).isEmpty();
        }

        @Test
        @DisplayName("with plenty of budget it retries normally")
        void retriesWhenTheBudgetAllowsIt() {
            when(delegate.findByCode("BUE"))
                    .thenThrow(new AirportCatalogUnavailableException("503"))
                    .thenReturn(Optional.of(BUENOS_AIRES));
            Clock clock = Clock.systemUTC();
            RetryingCityCatalogClient budgeted = new RetryingCityCatalogClient(
                    delegate,
                    RETRY,
                    duration -> {
                        waits.add(duration);
                        return true;
                    },
                    ATTEMPT_COST,
                    clock,
                    new SimpleMeterRegistry());

            Instant deadline = clock.instant().plusSeconds(30);
            assertThat(CatalogDeadline.within(deadline, () -> budgeted.findByCode("BUE")))
                    .contains(BUENOS_AIRES);

            verify(delegate, times(2)).findByCode("BUE");
            assertThat(waits).hasSize(1);
        }

        @Test
        @DisplayName("with no budget installed there is no cutoff: the retry behaves as always")
        void withoutABudgetNothingIsCut() {
            when(delegate.findByCode("BUE"))
                    .thenThrow(new AirportCatalogUnavailableException("503"))
                    .thenReturn(Optional.of(BUENOS_AIRES));
            RetryingCityCatalogClient budgeted = new RetryingCityCatalogClient(
                    delegate,
                    RETRY,
                    duration -> {
                        waits.add(duration);
                        return true;
                    },
                    ATTEMPT_COST,
                    Clock.systemUTC(),
                    new SimpleMeterRegistry());

            assertThat(budgeted.findByCode("BUE")).contains(BUENOS_AIRES);
            assertThat(waits).hasSize(1);
        }
    }

    @Nested
    @DisplayName("What changed compared to the previous policy")
    class PolicyChanges {

        @Test
        @DisplayName("a 429 is NOT retried: insisting means disobeying the provider that asked for room")
        void doesNotRetryThrottling() {
            // It used to be retried. The change is deliberate: the 429 does
            // count for the circuit —which is what really stops the traffic—
            // but repeating the request makes the provider's saturation worse
            // just when it is asking for room to breathe.
            when(delegate.findByCode("BUE")).thenThrow(new AirportCatalogThrottledException("429 from the catalog"));

            assertThatThrownBy(() -> client.findByCode("BUE")).isInstanceOf(AirportCatalogThrottledException.class);

            verify(delegate, times(1)).findByCode("BUE");
            assertThat(waits).isEmpty();
        }

        @Test
        @DisplayName("publishes the retry metric, which did not exist before")
        void publishesRetryMetrics() {
            // "Check the retry metric under load with the dependency down"
            // was impossible: there were only two log.warn calls.
            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            when(delegate.findByCode("BUE"))
                    .thenThrow(new AirportCatalogUnavailableException("503"))
                    .thenReturn(Optional.of(BUENOS_AIRES));
            RetryingCityCatalogClient metered = new RetryingCityCatalogClient(
                    delegate, RETRY, duration -> true, Duration.ZERO, Clock.systemUTC(), registry);

            metered.findByCode("BUE");

            assertThat(registry.find(RetryingCityCatalogClient.RETRIES)
                            .tag("result", "attempted")
                            .counter()
                            .count())
                    .isEqualTo(1);
            assertThat(registry.find(RetryingCityCatalogClient.RETRIES)
                            .tag("result", "recovered")
                            .counter()
                            .count())
                    .isEqualTo(1);
        }

        @Test
        @DisplayName("the worst case the policy declares matches the one computed from its numbers")
        void worstCaseBackoffIsDerivedAndNotWritten() {
            // The documented numbers are generated from the configuration
            // instead of being written by hand: the previous javadoc declared
            // 6.5 s because it left out the connect timeout, and the real one
            // was 7.8 s. Every derived calculation came out 17% short.
            RetryingCityCatalogClient.Retry twoAttempts =
                    new RetryingCityCatalogClient.Retry(2, Duration.ofMillis(100), Duration.ofMillis(200));

            assertThat(twoAttempts.worstCaseBackoff()).isEqualTo(Duration.ofMillis(100));

            RetryingCityCatalogClient.Retry threeAttempts =
                    new RetryingCityCatalogClient.Retry(3, Duration.ofMillis(100), Duration.ofMillis(200));
            assertThat(threeAttempts.worstCaseBackoff()).isEqualTo(Duration.ofMillis(300));
        }
    }

    @Test
    @DisplayName("the policy validates its parameters")
    void validatesThePolicy() {
        assertThatThrownBy(() -> new RetryingCityCatalogClient.Retry(0, Duration.ofMillis(1), Duration.ofMillis(1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RetryingCityCatalogClient.Retry(3, Duration.ZERO, Duration.ofMillis(500)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RetryingCityCatalogClient.Retry(3, Duration.ofMillis(500), Duration.ofMillis(100)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cannot be less");
    }

    @Test
    @DisplayName("requires a delegate, a policy and a sleeper")
    void validatesConstructorArguments() {
        assertThatThrownBy(() -> new RetryingCityCatalogClient(null, RETRY, duration -> true))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new RetryingCityCatalogClient(delegate, null, duration -> true))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new RetryingCityCatalogClient(delegate, RETRY, null))
                .isInstanceOf(NullPointerException.class);
    }
}
