package com.twa.reservations.infrastructure.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

/**
 * The two outbox cutoffs have to say the same thing.
 *
 * <p>The finding was that they did not. With {@code initial-backoff 5s},
 * {@code max-backoff 5m} and {@code max-attempts 10}, the ten attempts ran out
 * in about twenty minutes of wall-clock time and the {@code retry-ceiling: 6h}
 * <strong>never</strong> came into play: it was dead configuration. The pair
 * of numbers documented an intent ("six hours of retrying is a problem that
 * already has an owner") that did not happen, and a broker outage of more than
 * twenty minutes sent the whole outbox to the dead letter.
 *
 * <p>This test is what keeps them from diverging again: it computes the window
 * covered by the configured attempts and compares it with the time ceiling.
 */
@DisplayName("Outbox retry budget")
class OutboxRetryBudgetTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withUserConfiguration(Properties.class);

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(OutboxProperties.class)
    static class Properties {}

    @Test
    @DisplayName("the configured attempts cover at least the time ceiling: the ceiling rules, not the counter")
    void theAttemptBudgetCoversTheTimeCeiling() {
        runner.run(context -> {
            OutboxProperties properties = context.getBean(OutboxProperties.class);

            assertThat(properties.worstCaseRetryWindow())
                    .as(
                            "%d attempts from %s to %s cover %d min, and the ceiling is %d min",
                            properties.maxAttempts(),
                            properties.initialBackoff(),
                            properties.maxBackoff(),
                            properties.worstCaseRetryWindow().toMinutes(),
                            properties.retryCeiling().toMinutes())
                    .isGreaterThanOrEqualTo(properties.retryCeiling());
        });
    }

    @Test
    @DisplayName("the claim lease is raised to the worst case of a tick instead of being a standalone constant")
    void theClaimLeaseCoversTheWorstCaseTick() {
        runner.run(context -> {
            OutboxProperties properties = context.getBean(OutboxProperties.class);

            // batch-size × confirm-timeout: against a broker that accepts and
            // does not confirm, a tick of 50 messages lasts more than four
            // minutes. A two-minute lease let another instance re-claim
            // messages still in flight.
            Duration worstCaseTick =
                    Duration.ofSeconds(5).multipliedBy(properties.batchSize()).plusSeconds(30);

            assertThat(properties.withClaimLeaseAtLeast(worstCaseTick).claimLease())
                    .isGreaterThanOrEqualTo(worstCaseTick);
        });
    }

    @Test
    @DisplayName("the window is computed, not written: with the old pair the test would have failed")
    void theOldPairWouldHaveFailed() {
        OutboxProperties old = new OutboxProperties(
                Duration.ofSeconds(5),
                50,
                10,
                Duration.ofHours(6),
                Duration.ofSeconds(5),
                Duration.ofMinutes(5),
                Duration.ofMinutes(2),
                Duration.ofDays(7),
                Duration.ofSeconds(5));

        assertThat(old.worstCaseRetryWindow())
                .as("ten attempts ran out in ~20 min, not in six hours")
                .isLessThan(Duration.ofMinutes(25))
                .isLessThan(old.retryCeiling());
    }
}
