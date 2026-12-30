package com.twa.reservations.infrastructure.adapter.out.messaging;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.twa.reservations.application.exception.EventPublishException;
import com.twa.reservations.application.exception.EventRoutingException;
import com.twa.reservations.application.outbox.OutboxMessage;
import com.twa.reservations.application.port.out.EventPublisherPort;
import java.time.Clock;
import java.time.Duration;
import java.util.Date;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

/**
 * Publishes the facts to the RabbitMQ topic exchange.
 *
 * <h2>{@code DISPATCHED} only with the broker ack</h2>
 * AMQP {@code convertAndSend} is <em>fire and forget</em>: it returns as soon
 * as the bytes left the socket, long before the broker has written them.
 * Marking the message as dispatched at that point would be a lie, and the lie
 * is only discovered when the message is no longer in the outbox to retry it.
 * Here we wait for the <em>publisher confirm</em> and fail if it does not arrive
 * within {@code confirm-timeout}.
 *
 * <h2>An unroutable message is a failure, not a discard</h2>
 * It is published with {@code mandatory=true}. An exchange with no queue bound
 * discards what it receives <b>silently</b>: without this, a missing or
 * misspelled binding looks exactly like a healthy system, and notifications
 * get lost by the thousands without a single error line. With
 * {@code mandatory} the broker returns the message and the confirm arrives
 * negative.
 *
 * <h2>What is transient and what is not</h2>
 * The classification is done here and not in the dispatcher, because the only
 * one who knows whether the {@code 503} comes from the broker or the payload
 * does not serialize is whoever talks to the broker:
 * <ul>
 *   <li>{@link AmqpException}, confirm timeout, negative confirm →
 *       {@link EventPublishException}: <b>transient</b>, retried with
 *       backoff;</li>
 *   <li>payload that cannot be read → {@link IllegalStateException}:
 *       <b>permanent</b>, goes to the dead letter on the first attempt.
 *       Insisting with a broken payload burns the dispatcher without changing
 *       the result.</li>
 * </ul>
 *
 * <p>The timeouts belong <b>to this provider</b> and are not global, just like
 * the city catalog ones: the time a RabbitMQ confirm tolerates has no reason to
 * be the one of the next service that gets integrated.
 */
public class RabbitEventPublisher implements EventPublisherPort {

    private static final Logger log = LoggerFactory.getLogger(RabbitEventPublisher.class);

    private final RabbitTemplate rabbitTemplate;
    private final ObjectMapper objectMapper;
    private final String exchange;
    private final String source;
    private final Duration confirmTimeout;
    private final Clock clock;

    public RabbitEventPublisher(
            RabbitTemplate rabbitTemplate,
            ObjectMapper objectMapper,
            String exchange,
            String source,
            Duration confirmTimeout,
            Clock clock) {
        this.rabbitTemplate = Objects.requireNonNull(rabbitTemplate);
        this.objectMapper = Objects.requireNonNull(objectMapper);
        this.exchange = Objects.requireNonNull(exchange);
        this.source = Objects.requireNonNull(source);
        this.confirmTimeout = Objects.requireNonNull(confirmTimeout);
        this.clock = Objects.requireNonNull(clock);
    }

    @Override
    public void publish(OutboxMessage message) {
        Objects.requireNonNull(message, "Message is required");

        byte[] body = body(message);
        CorrelationData confirm = new CorrelationData(message.id());

        try {
            // The routing key IS the event type: there is no translation to
            // maintain between the name of the fact and that of the transport.
            rabbitTemplate.send(exchange, message.type(), amqpMessage(message, body), confirm);
        } catch (AmqpException e) {
            throw new EventPublishException(
                    "The broker did not accept %s (message %s): %s"
                            .formatted(message.type(), message.id(), e.getMessage()),
                    e);
        }

        awaitConfirm(message, confirm);

        // INFO carries what is needed to operate and identifies nobody outside
        // our database. The payload (route and travel date) goes to DEBUG.
        log.info(
                "[messaging] published type={} subject={} messageId={} sequence={}",
                message.type(),
                message.subject(),
                message.id(),
                message.sequence());
        log.debug("[messaging] messageId={} payload={}", message.id(), message.payload());
    }

    /**
     * Waits for the broker confirmation.
     *
     * <p>A negative confirm arrives in two cases and both are transient: the
     * queue rejected the publication because it was full ({@code reject-publish},
     * which is <em>backpressure</em> and not loss: the row piles up in the
     * outbox, where it can be seen and drained) or the message was not
     * routable.
     */
    private void awaitConfirm(OutboxMessage message, CorrelationData confirm) {
        CorrelationData.Confirm ack;
        try {
            ack = confirm.getFuture().get(confirmTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            reapAbandonedConfirms();
            throw new EventPublishException(
                    "The broker did not confirm message %s within %d ms"
                            .formatted(message.id(), confirmTimeout.toMillis()),
                    e);
        } catch (ExecutionException e) {
            throw new EventPublishException(
                    "Confirmation of message %s failed: %s".formatted(message.id(), e.getMessage()), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EventPublishException("Interrupted while waiting for the confirmation of " + message.id(), e);
        }

        // Order matters: a message returned for lack of a binding ALSO arrives
        // as a nack, so if the ack were checked first, our own topology error
        // would be reported as a broker failure and would open its circuit,
        // stopping the delivery of all the other events, which were going out
        // fine. The return is checked first.
        if (confirm.getReturned() != null) {
            throw new EventRoutingException(
                    ("Exchange '%s' returned message %s with routing key '%s': there is no queue bound. "
                                    + "It will be retried; the bindings need to be checked.")
                            .formatted(exchange, message.id(), message.type()));
        }
        if (ack == null || !ack.isAck()) {
            throw new EventPublishException(
                    ("The broker rejected message %s (%s): with 'mandatory' a message without a binding is an error, "
                                    + "not a silent discard")
                            .formatted(message.id(), ack == null ? "no response" : ack.getReason()));
        }
    }

    /**
     * Removes the abandoned confirms from the template.
     *
     * <p>When the {@code confirm-timeout} expires, an exception is thrown and
     * the {@code CorrelationData} is abandoned, but it stays in the template's
     * <em>pending confirms</em> map. With the broker accepting connections and
     * not confirming (the most awkward failure mode) that map grows by one
     * object per message during the whole outage: a slow dependency consuming
     * unbounded memory.
     *
     * <p>It is cleaned here, on the same path that produces it, and not in a
     * scheduled task: the sweep happens exactly when there is something to
     * sweep, and there is no extra scheduler to maintain.
     */
    private void reapAbandonedConfirms() {
        int pending = rabbitTemplate.getUnconfirmedCount();
        if (pending == 0) {
            return;
        }
        int reaped = rabbitTemplate.getUnconfirmed(confirmTimeout.toMillis()).size();
        if (reaped > 0) {
            log.warn(
                    "[messaging] {} abandoned confirmations discarded from the template ({} pending before)",
                    reaped,
                    pending);
        }
    }

    /**
     * The AMQP properties mirror the envelope.
     *
     * <p>They are not the contract (the body is) but a transport convenience:
     * the broker console and the consumer deduplicator read the
     * {@code messageId} without parsing the body.
     */
    private org.springframework.amqp.core.Message amqpMessage(OutboxMessage message, byte[] body) {
        MessageProperties properties = new MessageProperties();
        properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        properties.setContentEncoding("UTF-8");
        properties.setMessageId(message.id());
        properties.setType(message.type());
        properties.setTimestamp(Date.from(message.occurredAt()));
        if (message.correlationId() != null) {
            properties.setCorrelationId(message.correlationId());
        }
        properties.setHeader(MessagingTopology.SUBJECT_HEADER, message.subject());
        properties.setHeader(MessagingTopology.SCHEMA_VERSION_HEADER, message.schemaVersion());
        properties.setHeader(MessagingTopology.SEQUENCE_HEADER, message.sequence());
        // Persistent: a durable queue with transient messages loses everything
        // when the broker restarts, which is exactly what the outbox is trying
        // to avoid.
        properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        return new org.springframework.amqp.core.Message(body, properties);
    }

    private byte[] body(OutboxMessage message) {
        try {
            EventEnvelope envelope =
                    EventEnvelope.from(message, source, clock.instant(), objectMapper.readTree(message.payload()));
            return objectMapper.writeValueAsBytes(envelope);
        } catch (JsonProcessingException e) {
            // Permanent: the stored payload is not valid JSON. Retrying it gives
            // the same result, so the dispatcher sends it to the dead letter on
            // the first attempt instead of burning through the limit.
            throw new IllegalStateException(
                    "The stored payload of message %s is not valid JSON".formatted(message.id()), e);
        }
    }
}
