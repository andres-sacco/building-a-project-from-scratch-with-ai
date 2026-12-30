package com.twa.reservations.application.notification;

import java.time.Instant;
import java.util.Objects;

/**
 * Notification emitted from a received fact.
 *
 * <p>Deliberately poor in data. It carries the {@code messageId} (to be able
 * to tie it to the message that produced it, and so that a duplicate hits a
 * {@code UNIQUE} instead of turning into a second notice), the reservation,
 * the recipient by internal id, and the order.
 *
 * <p>What it does <b>not</b> carry, and this is not negotiable: the passenger's
 * email, name, document or payment data. The route and the travel date travel
 * in the message because nothing can be written without them, but there is no
 * need to store them in the delivery record.
 *
 * @param messageId  idempotency key of the message that originated it
 * @param type       type of the fact
 * @param subject    reservation id
 * @param userId     recipient, by internal id
 * @param sequence   order of the fact within the reservation
 * @param occurredAt when the fact happened (not when it was delivered)
 */
public record NotificationDelivery(
        String messageId, String type, String subject, String userId, long sequence, Instant occurredAt) {

    public NotificationDelivery {
        Objects.requireNonNull(messageId, "messageId is required");
        Objects.requireNonNull(type, "type is required");
        Objects.requireNonNull(subject, "subject is required");
        Objects.requireNonNull(userId, "userId is required");
        Objects.requireNonNull(occurredAt, "occurredAt is required");
    }
}
