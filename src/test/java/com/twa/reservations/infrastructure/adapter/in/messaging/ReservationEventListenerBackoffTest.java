package com.twa.reservations.infrastructure.adapter.in.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.twa.reservations.application.port.in.ProcessReservationEventUseCase;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

/**
 * The consumer backoff: growing and with jitter.
 *
 * <p>It used to be fixed and without jitter, and that had two consequences
 * that added up. All the messages that failed together came back
 * <em>together</em>, exactly 30 s later, against a target that was still
 * down; and five synchronized rounds covered 150 s, so a consumer outage
 * longer than two and a half minutes drained the queue to the dead letter in
 * bulk.
 */
@DisplayName("Consumer backoff")
class ReservationEventListenerBackoffTest {

    private static final Duration INITIAL = Duration.ofSeconds(30);
    private static final Duration MAX = Duration.ofMinutes(10);

    private final ReservationEventListener listener = new ReservationEventListener(
            mock(ProcessReservationEventUseCase.class),
            new InboundEnvelopeParser(new ObjectMapper()),
            mock(RabbitTemplate.class),
            5,
            INITIAL,
            MAX,
            new SimpleMeterRegistry());

    @Test
    @DisplayName("grows: the fifth round waits much longer than the first")
    void theDelayGrows() {
        assertThat(listener.retryDelay(0)).isBetween(Duration.ofMillis(22_500), INITIAL);
        assertThat(listener.retryDelay(1)).isBetween(Duration.ofSeconds(45), Duration.ofSeconds(60));
        assertThat(listener.retryDelay(4))
                .as("five rounds cover minutes, not 150 seconds")
                .isGreaterThan(Duration.ofMinutes(5));
    }

    @Test
    @DisplayName("the five rounds cover much more than a typical consumer outage")
    void theFiveRoundsCoverALongOutage() {
        Duration total = Duration.ZERO;
        for (int round = 0; round < 5; round++) {
            total = total.plus(listener.retryDelay(round));
        }

        assertThat(total)
                .as("it used to be 150 s in total: a 2 min 30 s outage drained the queue to the DLQ")
                .isGreaterThan(Duration.ofMinutes(10));
    }

    @Test
    @DisplayName("never exceeds the cap, which is the TTL of the wait queue")
    void theDelayNeverExceedsTheQueueTtl() {
        for (int round = 0; round < 20; round++) {
            assertThat(listener.retryDelay(round)).as("round %d", round).isLessThanOrEqualTo(MAX);
        }
    }

    @Test
    @DisplayName("has jitter: twenty messages that failed together do not come back together")
    void theDelayIsJittered() {
        Set<Long> sample = new HashSet<>();
        for (int i = 0; i < 100; i++) {
            sample.add(listener.retryDelay(2).toMillis());
        }

        // Without jitter this would give a single value repeated a hundred
        // times. We do not require all hundred to be different (the draw can
        // repeat), only that there is real spread.
        assertThat(sample).hasSizeGreaterThan(10);
    }

    @Test
    @DisplayName("the jitter is spread over the last quarter: it bounds head-of-line blocking")
    void theJitterIsBoundedToTheLastQuarter() {
        // With a single wait queue, a message with a long expiration at the
        // head delays the ones behind it. Drawing from the top quarter bounds
        // that delay to 25% of the step, instead of letting it grow to the
        // whole step.
        for (int i = 0; i < 200; i++) {
            assertThat(listener.retryDelay(1)).isBetween(Duration.ofSeconds(45), Duration.ofSeconds(60));
        }
    }
}
