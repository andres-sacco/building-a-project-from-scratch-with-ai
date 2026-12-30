package com.twa.reservations.infrastructure.adapter.out.messaging;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.GetResponse;
import com.twa.reservations.infrastructure.logging.LogFields;
import com.twa.reservations.infrastructure.logging.Throwables;
import com.twa.reservations.infrastructure.security.OpsActor;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

/**
 * Consumer dead letter on top of RabbitMQ.
 *
 * <p>It works with the raw channel and not with the {@code RabbitTemplate}
 * helpers for a concrete reason: each helper takes its own channel, so a
 * "take" and "put" sequence done with them <b>is not atomic</b> and a failure
 * in the middle empties the dead letter. Everything here runs on a single
 * transacted channel.
 *
 * <h2>{@code peek} does not consume, and goes through a channel WITHOUT a transaction</h2>
 * {@code basicGet} without auto-ack and then {@code basicNack} with
 * {@code requeue=true}: the message goes back to the queue, in its place, and
 * without having been republished. RabbitMQ has no real "look without taking";
 * this is the closest you get without altering the queue.
 *
 * <p>It goes through a channel without a transaction on purpose: in RabbitMQ
 * {@code basic.nack} is <b>not</b> transactional, so inside a
 * {@code tx.commit} the requeue is discarded and looking at the dead letter
 * would empty it (the worst possible error in this tool). No transaction is
 * needed: they are two operations without publishing, and if the process dies
 * between them, closing the channel returns everything unacknowledged to the
 * queue.
 *
 * <h2>{@code replay} moves, it does not copy</h2>
 * {@code basicGet} + {@code basicPublish} to the main queue + {@code ack}, all
 * in the same channel transaction: either it moved or it is still in the DLQ,
 * never in both. The {@code messageId} is kept, so whatever was already
 * applied is deduplicated on the other side and reprocessing is safe instead
 * of a gamble.
 */
public class RabbitDeadLetterQueue implements DeadLetterQueue {

    private static final Logger log = LoggerFactory.getLogger(RabbitDeadLetterQueue.class);

    /** Direct publication to a queue: empty exchange, routing key = queue name. */
    private static final String DEFAULT_EXCHANGE = "";

    private final RabbitTemplate transactedTemplate;
    private final RabbitTemplate inspectionTemplate;
    private final RabbitAdmin admin;

    public RabbitDeadLetterQueue(
            RabbitTemplate transactedTemplate, RabbitTemplate inspectionTemplate, RabbitAdmin admin) {
        this.transactedTemplate = Objects.requireNonNull(transactedTemplate);
        this.inspectionTemplate = Objects.requireNonNull(inspectionTemplate);
        this.admin = Objects.requireNonNull(admin);
    }

    @Override
    public long depth() {
        try {
            Properties queue = admin.getQueueProperties(MessagingTopology.DLQ);
            if (queue == null) {
                return -1L;
            }
            Object count = queue.get(RabbitAdmin.QUEUE_MESSAGE_COUNT);
            return count == null ? 0L : ((Number) count).longValue();
        } catch (AmqpException e) {
            // Without a broker we cannot know. A zero would be a false
            // statement, and on a dashboard that alerts on '> 0' a false
            // statement reassures.
            log.atDebug()
                    .addKeyValue(LogFields.EVENT, "messaging.dlq_unreadable")
                    .addKeyValue(LogFields.EXCEPTION_CLASS, Throwables.classOf(e))
                    .addKeyValue(LogFields.REASON, Throwables.reasonOf(e))
                    .log("Could not read the DLQ depth: the gauge returns the sentinel");
            return -1L;
        }
    }

    @Override
    public List<DeadLetter> peek(int limit) {
        int capped = Math.clamp(limit, 1, 200);
        List<DeadLetter> found = inspectionTemplate.execute(channel -> {
            List<DeadLetter> messages = new ArrayList<>();
            List<Long> tags = new ArrayList<>();
            for (int i = 0; i < capped; i++) {
                GetResponse response = channel.basicGet(MessagingTopology.DLQ, false);
                if (response == null) {
                    break;
                }
                messages.add(describe(response));
                tags.add(response.getEnvelope().getDeliveryTag());
            }
            for (Long tag : tags) {
                // requeue=true: they go back to the queue without being republished.
                channel.basicNack(tag, false, true);
            }
            return messages;
        });
        return found == null ? List.of() : List.copyOf(found);
    }

    @Override
    public int replay(int max) {
        int capped = Math.clamp(max, 1, 5000);
        Integer moved = transactedTemplate.execute(channel -> {
            int count = 0;
            for (int i = 0; i < capped; i++) {
                GetResponse response = channel.basicGet(MessagingTopology.DLQ, false);
                if (response == null) {
                    break;
                }
                // The retry round is reset: the replay happens after fixing the
                // cause, and starting with the rounds used up would send the
                // message back to the DLQ at the first hiccup.
                AMQP.BasicProperties properties = withAttemptReset(response.getProps());
                // Direct publication to the queue and not to the exchange: the
                // replay reinjects into this consumer and does not fan out
                // again to others, which may have already processed the
                // message without problems.
                channel.basicPublish(
                        DEFAULT_EXCHANGE, MessagingTopology.CONSUMER_QUEUE, properties, response.getBody());
                channel.basicAck(response.getEnvelope().getDeliveryTag(), false);
                count++;
            }
            return count;
        });
        int total = moved == null ? 0 : moved;
        log.atInfo()
                .addKeyValue(LogFields.EVENT, LogFields.OUTBOX_REQUEUED)
                .addKeyValue("queue", MessagingTopology.CONSUMER_QUEUE)
                .addKeyValue(LogFields.COUNT, total)
                .addKeyValue(LogFields.ACTOR, OpsActor.current())
                .log("Messages requeued from the consumer dead letter");
        return total;
    }

    private static AMQP.BasicProperties withAttemptReset(AMQP.BasicProperties original) {
        Map<String, Object> headers =
                original.getHeaders() == null ? new HashMap<>() : new HashMap<>(original.getHeaders());
        headers.put(MessagingTopology.ATTEMPT_HEADER, 0);
        headers.remove(MessagingTopology.DEAD_LETTER_REASON_HEADER);
        // 'x-death' is removed: if it stays, the quorum queue x-delivery-limit
        // counts the old deliveries and the message goes back to the DLQ right
        // away.
        headers.remove("x-death");
        return original.builder().headers(headers).build();
    }

    private static DeadLetter describe(GetResponse response) {
        AMQP.BasicProperties properties = response.getProps();
        Map<String, Object> headers = properties.getHeaders() == null ? Map.of() : properties.getHeaders();
        return new DeadLetter(
                properties.getMessageId(),
                properties.getType(),
                header(headers, MessagingTopology.SUBJECT_HEADER),
                headers.get(MessagingTopology.SEQUENCE_HEADER) instanceof Number n ? n.longValue() : -1L,
                headers.get(MessagingTopology.ATTEMPT_HEADER) instanceof Number n ? n.intValue() : 0,
                headers.containsKey(MessagingTopology.DEAD_LETTER_REASON_HEADER)
                        ? String.valueOf(headers.get(MessagingTopology.DEAD_LETTER_REASON_HEADER))
                        : "no reason recorded");
    }

    private static String header(Map<String, Object> headers, String name) {
        Object value = headers.get(name);
        return value == null ? "" : String.valueOf(value);
    }
}
