package com.twa.reservations.application.port.in;

import com.twa.reservations.application.outbox.OutboxDispatchResult;

/**
 * Inbound port: send the pending notifications to the external system.
 *
 * <p>It is a use case of its own, triggered by the system and not by a user.
 * Having the port (instead of the scheduler calling the concrete service) lets
 * us change the trigger (scheduled task, queue consumer, an operations
 * endpoint) without touching the dispatch logic.
 */
public interface DispatchPendingNotificationsUseCase {

    /**
     * Processes a batch of pending notifications.
     *
     * @param batchSize maximum number of messages to take; must be positive
     */
    OutboxDispatchResult dispatchPending(int batchSize);

    /**
     * Dispatches <strong>one</strong> message as a probe call, without using up
     * its attempt if it fails.
     *
     * <p>It is what the relay fires when the broker circuit is half-open: a
     * real publication is needed to know whether the destination came back,
     * but that publication cannot bring a message that did nothing wrong
     * closer to the dead letter. If the probe fails, the message is released
     * with its counter intact.
     */
    OutboxDispatchResult dispatchProbe();
}
