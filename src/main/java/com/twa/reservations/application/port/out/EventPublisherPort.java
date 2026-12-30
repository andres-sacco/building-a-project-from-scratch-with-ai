package com.twa.reservations.application.port.out;

import com.twa.reservations.application.exception.EventPublishException;
import com.twa.reservations.application.outbox.OutboxMessage;

/**
 * Outbound port to publish facts that already happened.
 *
 * <p>It replaces the old {@code NotificationPort}: the port is still the same
 * concept (an exit to dispatch facts) but the name was a lie as soon as the
 * destination became an exchange. "Notifications" names a consumer the
 * producer should not know about; here nobody knows whether there is one,
 * three or none.
 *
 * <p>No use case calls it directly: the outbox dispatcher invokes it, outside
 * the user's operation. An outage of the destination does not affect the
 * availability of reservations.
 *
 * <p>It receives the whole {@link OutboxMessage} and not the domain event, and
 * that is the fix for a concrete defect: the {@code messageId} and the
 * {@code sequence} have to reach the consumer. We ask it for idempotency and
 * tolerance to disorder; without those two values it has nothing to pay for
 * them with.
 */
public interface EventPublisherPort {

    /**
     * Publishes the message and does not return until it has confirmation from
     * the destination.
     *
     * <p>Delivery is <em>at-least-once</em>: the same message may be published
     * more than once (a retry after a lost ack), and the message {@code id} is
     * stable across those retries precisely so that the consumer can
     * deduplicate.
     *
     * @throws EventPublishException if the failure is transient and it must be retried
     * @throws RuntimeException      any other exception is interpreted as a
     *                               permanent failure and the message goes to the
     *                               dead letter without retries
     */
    void publish(OutboxMessage message);
}
