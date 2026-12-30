package com.twa.reservations.application.port.out;

import com.twa.reservations.application.notification.NotificationDelivery;

/**
 * Consumer side effect: emit the notification for the received fact.
 *
 * <p>It exists as a port and not as a log line for a practical reason: without
 * an effect that can be counted there is no way to prove that processing the
 * same message twice leaves exactly the same state, which is the property all
 * this idempotency machinery promises.
 *
 * <p>The recipient is identified by internal user id. Resolving the contact
 * data belongs to the owner of the channel: there is never an email here.
 */
public interface NotificationDeliveryPort {

    /** Records the delivery. It takes part in the use case's transaction. */
    void deliver(NotificationDelivery delivery);

    /** Deliveries recorded for a reservation; only for inspection and tests. */
    int countFor(String subject);
}
