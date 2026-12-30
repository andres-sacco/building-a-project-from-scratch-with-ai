package com.twa.reservations.infrastructure.adapter.out.inbox;

import com.twa.reservations.application.notification.NotificationDelivery;
import com.twa.reservations.application.port.out.NotificationDeliveryPort;
import com.twa.reservations.infrastructure.jdbc.Utc;
import com.twa.reservations.infrastructure.logging.LogFields;
import java.time.Clock;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Consumer effect: one row per notification issued.
 *
 * <p>In the real system this would be the delivery through the channel (mail,
 * push, SMS) and its record. Here it is recorded, and the record is enough for
 * what matters: that the {@code UNIQUE} on {@code message_id} turns a second
 * processing of the same message into a database error instead of a second
 * notice to the user. It is the second safety net, below deduplication.
 *
 * <p>No contact data: the recipient is the user's internal id. The email
 * belongs to the channel owner and is neither sent nor stored here.
 */
@Repository
public class JdbcNotificationDeliveryLog implements NotificationDeliveryPort {

    private static final Logger log = LoggerFactory.getLogger(JdbcNotificationDeliveryLog.class);

    private final JdbcTemplate jdbcTemplate;
    private final Clock clock;

    public JdbcNotificationDeliveryLog(JdbcTemplate jdbcTemplate, Clock clock) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
        this.clock = Objects.requireNonNull(clock);
    }

    @Override
    public void deliver(NotificationDelivery delivery) {
        Objects.requireNonNull(delivery, "Delivery is required");
        jdbcTemplate.update(
                """
                INSERT INTO notification_delivery
                    (message_id, type, reservation_id, user_id, sequence, occurred_at, delivered_at)
                VALUES (?::uuid, ?, ?, ?, ?, ?, ?)
                """,
                delivery.messageId(),
                delivery.type(),
                delivery.subject(),
                delivery.userId(),
                delivery.sequence(),
                Utc.param(delivery.occurredAt()),
                Utc.param(clock.instant()));

        // The recipient by internal id, which outside our database is not
        // personal data. Neither the email nor the travel route goes in here.
        //
        // At DEBUG and not at INFO: it duplicates exactly what
        // `ProcessReservationEventService` already says with
        // `event=consumer.applied` about the same `messageId`. That is 10,500
        // lines per day that add nothing the other one does not have.
        log.atDebug()
                .addKeyValue(LogFields.EVENT, "notification.delivered")
                .addKeyValue(LogFields.EVENT_TYPE, delivery.type())
                .addKeyValue(LogFields.SUBJECT, delivery.subject())
                .addKeyValue(LogFields.USER_ID, delivery.userId())
                .addKeyValue(LogFields.MESSAGE_ID, delivery.messageId())
                .log("Notification issued");
    }

    @Override
    public int countFor(String subject) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM notification_delivery WHERE reservation_id = ?", Integer.class, subject);
        return count == null ? 0 : count;
    }
}
