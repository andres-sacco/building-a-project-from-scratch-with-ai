package com.twa.reservations.infrastructure.config;

import com.twa.reservations.infrastructure.adapter.out.messaging.MessagingTopology;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Messaging configuration.
 *
 * <p>The timeouts belong <b>to this provider</b> and are not global, following
 * the decision that already governs the city catalog: the time a RabbitMQ
 * <em>publisher confirm</em> tolerates does not have to be the same as that of
 * the next service to be integrated.
 *
 * @param enabled         with {@code false} the publisher that only logs is
 *                        used: the application starts and the tests run
 *                        without a broker, just as they start without Redis
 *                        and without the catalog. It is the same pattern, with
 *                        the same risk (someone leaving it off where it should
 *                        not be) and the same mitigation: a warning on every
 *                        startup
 * @param exchange        topic exchange the relay publishes to. It is the only
 *                        thing the producer needs to know about the topology
 * @param source          URN of the sender. It goes in the envelope and it is
 *                        what keeps a staging message from being processed as
 *                        a production one
 * @param confirmTimeout  how long to wait for the broker's confirmation before
 *                        treating the publication as failed. Without waiting
 *                        for it, the message would be marked as dispatched as
 *                        soon as the bytes leave the socket, which is long
 *                        before the broker has written them
 * @param declareConsumerTopology also declares the consumer queues. Only
 *                        locally: it is what makes {@code docker compose up}
 *                        leave the full circuit running. Declaring them is,
 *                        technically, knowing who consumes; in any other
 *                        environment the application declares only the
 *                        exchange and each consumer declares and binds its own
 *                        queue
 * @param consumerEnabled starts the reference consumer of this repository. In
 *                        production the consumer is the notification service
 *                        and this is off
 * @param retryDelay      wait of the retry queue (its {@code x-message-ttl}).
 *                        The backoff lives there and not in a {@code sleep} in
 *                        the handler, which would hold the channel and stall
 *                        the healthy messages behind it
 * @param maxRetryRounds  retry rounds before the DLQ
 * @param queueMaxLength  limit of the main queue. When it is full it rejects
 *                        the publication instead of discarding silently: the
 *                        row piles up in the outbox, which is where it can be
 *                        seen, measured and drained
 */
@ConfigurationProperties(prefix = "reservations.messaging")
public record MessagingProperties(
        boolean enabled,
        String exchange,
        String source,
        Duration confirmTimeout,
        boolean declareConsumerTopology,
        boolean consumerEnabled,
        Duration retryDelay,
        Duration maxRetryDelay,
        int maxRetryRounds,
        int queueMaxLength,
        int retryQueueMaxLength,
        CircuitBreakerProperties circuitBreaker) {

    /**
     * Default thresholds of the broker circuit.
     *
     * <p>Minimum 5 and window 20, much lower than the catalog's: the relay
     * publishes little and in batches, so requiring twenty minimum calls would
     * delay the opening until the middle of the first batch. Five consecutive
     * publishing failures against a broker are not ambiguous.
     *
     * <p>Failure 60%, higher than the rest, because an isolated failure can be
     * a full queue for a single routing key and not the whole broker.
     *
     * <p>Open for 60 s, the only case where the long default is the right one:
     * nobody is waiting, the message is safe in the outbox and <em>probing is
     * expensive</em> (connect plus confirm for each probe).
     */
    private static final CircuitBreakerProperties CIRCUIT_DEFAULTS = new CircuitBreakerProperties(
            true, 20, 5, 60, Duration.ofSeconds(2), 60, Duration.ofSeconds(60), 2, true, Duration.ofMinutes(30));

    public MessagingProperties {
        if (exchange == null || exchange.isBlank()) {
            exchange = MessagingTopology.EVENTS_EXCHANGE;
        }
        if (source == null || source.isBlank()) {
            source = "urn:twa:flight-reservations";
        }
        if (confirmTimeout == null || confirmTimeout.isNegative() || confirmTimeout.isZero()) {
            confirmTimeout = Duration.ofSeconds(5);
        }
        if (retryDelay == null || retryDelay.isNegative() || retryDelay.isZero()) {
            retryDelay = Duration.ofSeconds(30);
        }
        if (maxRetryDelay == null || maxRetryDelay.compareTo(retryDelay) < 0) {
            maxRetryDelay = Duration.ofMinutes(10);
        }
        if (maxRetryRounds < 1) {
            maxRetryRounds = 5;
        }
        if (queueMaxLength < 1) {
            queueMaxLength = 100_000;
        }
        if (retryQueueMaxLength < 1) {
            // One order of magnitude less than the main one: the waiting
            // queue is a retry buffer, not a backlog. If it ever fills up,
            // the problem is not its size.
            retryQueueMaxLength = 10_000;
        }
        circuitBreaker = CircuitBreakerProperties.merge(circuitBreaker, CIRCUIT_DEFAULTS);
    }
}
