package com.twa.reservations.infrastructure.adapter.in.ops;

import com.twa.reservations.application.outbox.OutboxDispatchResult;
import com.twa.reservations.application.port.in.DispatchPendingNotificationsUseCase;
import com.twa.reservations.infrastructure.adapter.out.outbox.OutboxAdmin;
import com.twa.reservations.infrastructure.adapter.out.outbox.OutboxStats;
import com.twa.reservations.infrastructure.logging.LogFields;
import com.twa.reservations.infrastructure.security.OpsActor;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.actuate.endpoint.annotation.DeleteOperation;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.boot.actuate.endpoint.annotation.Selector;
import org.springframework.boot.actuate.endpoint.annotation.WriteOperation;
import org.springframework.lang.Nullable;

/**
 * {@code outbox} endpoint on the management port: the producer dead letter
 * with its way back.
 *
 * <p>It is the piece that turns {@code FAILED} from a terminal state nobody
 * hears about into a dead letter with an owner: you can see what was lost, why,
 * and resend it after fixing the cause. Before, the only trace was a log line
 * that disappeared with the restart.
 *
 * <h2>Why here and not in the API</h2>
 * It lives on the management port (9090), which is not exposed externally. It
 * is the structural mitigation the rest of the actuator already uses: there is
 * no need to get the authorization of an endpoint that requeues messages right
 * if the port is not reachable from the network.
 *
 * <h2>Requeuing cannot duplicate</h2>
 * It depends on {@code pollPending} <em>claiming</em> the message. Without that
 * claim, this endpoint would be the second concurrent caller of the relay and
 * both would publish the same message. That is why the claim was implemented
 * first.
 *
 * <p>And even so, delivery is still at-least-once: if the message had already
 * been published and what failed was the ack, requeuing it publishes it again.
 * The consumer deduplicates by {@code messageId}, which does not change with
 * the replay.
 *
 * <p>The listing does not return the payload: it carries a route and a travel
 * date tied to a user, and this is viewed from a console. For the content, you
 * have to query the table.
 */
@Endpoint(id = "outbox")
public class OutboxEndpoint {

    private static final Logger log = LoggerFactory.getLogger(OutboxEndpoint.class);

    private final OutboxAdmin outbox;
    private final DispatchPendingNotificationsUseCase dispatchNotifications;

    public OutboxEndpoint(OutboxAdmin outbox, DispatchPendingNotificationsUseCase dispatchNotifications) {
        this.outbox = Objects.requireNonNull(outbox);
        this.dispatchNotifications = Objects.requireNonNull(dispatchNotifications);
    }

    /** {@code GET /actuator/outbox} — status and dead letter. */
    @ReadOperation
    public Map<String, Object> read() {
        OutboxStats stats = outbox.stats();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("pending", stats.pending());
        body.put("lagSeconds", stats.lag().toSeconds());
        body.put("dead", stats.dead());
        body.put("dispatchedRetained", stats.dispatched());
        body.put("deadLetter", outbox.deadLetter(50));
        return body;
    }

    /** {@code GET /actuator/outbox/{id}} — a single dead message. */
    @ReadOperation
    public OutboxAdmin.DeadOutboxMessage readOne(@Selector String messageId) {
        return outbox.deadLetter(500).stream()
                .filter(message -> message.id().equals(messageId))
                .findFirst()
                .orElse(null);
    }

    /**
     * {@code POST /actuator/outbox} — requeues the dead letter.
     *
     * <p>With {@code messageId} it requeues one; without it, all of them. With
     * {@code dispatch=true} it also runs a relay batch right away, so you do not
     * have to wait for the next tick to see the result of the fix.
     */
    @WriteOperation
    public Map<String, Object> replay(
            @Nullable String messageId, @Nullable Boolean dispatch, @Nullable Integer batchSize) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (messageId != null && !messageId.isBlank()) {
            body.put("replayed", outbox.replay(messageId) ? 1 : 0);
            body.put("messageId", messageId);
        } else {
            body.put("replayed", outbox.replayAll());
        }
        if (Boolean.TRUE.equals(dispatch)) {
            OutboxDispatchResult result =
                    dispatchNotifications.dispatchPending(batchSize == null || batchSize <= 0 ? 50 : batchSize);
            body.put("dispatched", result.dispatched());
            body.put("failed", result.failed());
            body.put("deferred", result.deferred());
        }
        return body;
    }

    /**
     * {@code DELETE /actuator/outbox} — manual purge of the dispatched messages.
     *
     * <p>The regular purge is done by the scheduler; this exists to drain by
     * hand when the table grew because a purge did not run.
     */
    @DeleteOperation
    public Map<String, Object> purge(@Nullable Integer olderThanDays) {
        int days = olderThanDays == null || olderThanDays < 0 ? 7 : olderThanDays;
        int purged = outbox.purgeDispatchedBefore(java.time.Instant.now().minus(java.time.Duration.ofDays(days)));
        // This operation DELETES production rows and left no trace at all
        // (finding 25). Now it leaves one, with the actor and with the
        // correlationId set by the management context filter.
        log.atInfo()
                .addKeyValue(LogFields.EVENT, LogFields.OUTBOX_PURGED)
                .addKeyValue(LogFields.PURGED, purged)
                .addKeyValue("olderThanDays", days)
                .addKeyValue(LogFields.ACTOR, OpsActor.current())
                .log("Manual outbox purge");
        return Map.of("purged", purged, "olderThanDays", days);
    }
}
