package com.twa.reservations.infrastructure.adapter.in.ops;

import com.twa.reservations.infrastructure.adapter.out.messaging.DeadLetterQueue;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.boot.actuate.endpoint.annotation.WriteOperation;
import org.springframework.lang.Nullable;

/**
 * {@code messaging-dlq} endpoint on the management port: the dead letter of
 * the <b>consumer</b>.
 *
 * <p>It is separate from the {@code outbox} endpoint because these are two
 * different failures: "we could not publish" and "they could not process".
 * Merging them into one endpoint would give a number nobody knows whom to hand
 * over to.
 *
 * <p>A {@code depth} of {@code -1} means "unknown" (there is no broker), not
 * "empty". The difference matters on a dashboard with an alert on
 * {@code > 0}: a false zero is reassuring.
 */
@Endpoint(id = "messaging-dlq")
public class DeadLetterEndpoint {

    private final DeadLetterQueue deadLetterQueue;

    public DeadLetterEndpoint(DeadLetterQueue deadLetterQueue) {
        this.deadLetterQueue = Objects.requireNonNull(deadLetterQueue);
    }

    /** {@code GET /actuator/messaging-dlq} — depth and sample, without consuming. */
    @ReadOperation
    public Map<String, Object> read() {
        Map<String, Object> body = new LinkedHashMap<>();
        long depth = deadLetterQueue.depth();
        body.put("depth", depth);
        body.put("known", depth >= 0);
        body.put("messages", deadLetterQueue.peek(20));
        return body;
    }

    /**
     * {@code POST /actuator/messaging-dlq} — requeues the DLQ to the main
     * queue, for use after fixing the cause.
     *
     * <p>It moves, it does not copy, and it keeps the {@code messageId}: anything
     * already applied is deduplicated and does not produce a second effect.
     */
    @WriteOperation
    public Map<String, Object> replay(@Nullable Integer max) {
        int limit = max == null || max <= 0 ? 100 : max;
        return Map.of("requeued", deadLetterQueue.replay(limit), "max", limit);
    }
}
