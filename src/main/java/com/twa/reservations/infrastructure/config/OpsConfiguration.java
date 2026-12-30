package com.twa.reservations.infrastructure.config;

import com.twa.reservations.application.port.in.DispatchPendingNotificationsUseCase;
import com.twa.reservations.infrastructure.adapter.in.ops.DeadLetterEndpoint;
import com.twa.reservations.infrastructure.adapter.in.ops.OutboxEndpoint;
import com.twa.reservations.infrastructure.adapter.out.messaging.DeadLetterQueue;
import com.twa.reservations.infrastructure.adapter.out.outbox.OutboxAdmin;
import com.twa.reservations.infrastructure.adapter.out.outbox.OutboxMetrics;
import org.springframework.boot.actuate.autoconfigure.endpoint.condition.ConditionalOnAvailableEndpoint;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Operations tooling for messaging: the metrics and the two dead letter
 * endpoints.
 *
 * <p>They are together because they answer the same question from two sides.
 * The metric warns that something got stuck; the endpoint lets you look at it
 * and fix it. Without the first nobody finds out; without the second, finding
 * out is useless.
 *
 * <p>The endpoints live on the management port (9090), which is not exposed
 * to the outside. {@code @ConditionalOnAvailableEndpoint} wires them only if
 * the configuration exposes them: an endpoint that requeues messages is not
 * registered "just in case".
 */
@Configuration
public class OpsConfiguration {

    /**
     * Gauges of the outbox and of the DLQ.
     *
     * <p>The DLQ depth arrives as a {@code Supplier} and not as a direct
     * dependency so that the gauge is not tied to the lifecycle of the broker
     * adapter: if there is no broker, it returns "I don't know" instead of
     * preventing the other four series from being registered.
     */
    @Bean
    public OutboxMetrics outboxMetrics(
            OutboxAdmin outbox, DeadLetterQueue deadLetterQueue, OutboxProperties properties) {
        return new OutboxMetrics(outbox, deadLetterQueue::depth, properties.metricsCache());
    }

    @Bean
    @ConditionalOnAvailableEndpoint(endpoint = OutboxEndpoint.class)
    public OutboxEndpoint outboxEndpoint(
            OutboxAdmin outbox, DispatchPendingNotificationsUseCase dispatchNotifications) {
        return new OutboxEndpoint(outbox, dispatchNotifications);
    }

    @Bean
    @ConditionalOnAvailableEndpoint(endpoint = DeadLetterEndpoint.class)
    public DeadLetterEndpoint deadLetterEndpoint(DeadLetterQueue deadLetterQueue) {
        return new DeadLetterEndpoint(deadLetterQueue);
    }
}
