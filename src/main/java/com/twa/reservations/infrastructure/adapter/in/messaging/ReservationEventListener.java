package com.twa.reservations.infrastructure.adapter.in.messaging;

import com.twa.reservations.application.exception.UnprocessableEventException;
import com.twa.reservations.application.port.in.EventProcessingOutcome;
import com.twa.reservations.application.port.in.InboundEvent;
import com.twa.reservations.application.port.in.ProcessReservationEventUseCase;
import com.twa.reservations.infrastructure.adapter.out.messaging.MessagingTopology;
import com.twa.reservations.infrastructure.logging.LogFields;
import com.twa.reservations.infrastructure.logging.LogSanitizer;
import com.twa.reservations.infrastructure.logging.MdcTaskDecorator;
import com.twa.reservations.infrastructure.logging.Throwables;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

/**
 * Inbound adapter: consumes the work queue and delegates to the use case.
 *
 * <p><b>It has no business logic.</b> It parses the envelope, calls
 * {@link ProcessReservationEventUseCase} and translates the result into a
 * transport decision: acknowledge, send to wait or send to the dead letter.
 * What each result means is decided by the application; how that is told to
 * the broker, by this adapter. It is the same split there is between the REST
 * controller and its use cases.
 *
 * <h2>The retry is a single operation, and that is why it is atomic</h2>
 * The container runs with a <b>transacted channel</b>: the publication to the
 * wait queue and the {@code ack} of the original are committed together in the
 * broker. Republishing and then acknowledging (two operations) has a window: a
 * crash in between leaves the message in the wait queue <em>and</em>
 * unacknowledged, so the queue delivers it again and the message
 * <b>multiplies</b> on every round. With the channel transaction that window
 * does not exist.
 *
 * <p>And even if it did, deduplication by {@code messageId} contains it,
 * because it runs <b>before</b> the decision to retry: it is the first thing
 * the use case does.
 *
 * <h2>The backoff does not put the handler to sleep</h2>
 * The wait lives in the TTL of the wait queue, not in a {@code sleep} in here:
 * sleeping in the handler holds the channel and stalls the healthy messages
 * that came behind the poison one.
 *
 * <h2>Transient and permanent are handled differently</h2>
 * {@link UnprocessableEventException} goes straight to the dead letter: a
 * payload that does not match the schema or an unknown type is not fixed by
 * retrying. Any other failure is treated as transient and retried with backoff
 * up to the maximum number of rounds.
 */
public class ReservationEventListener {

    private static final Logger log = LoggerFactory.getLogger(ReservationEventListener.class);

    public static final String CONSUMED = "reservations.messaging.consumed";
    public static final String OUT_OF_ORDER = "reservations.messaging.out-of-order";
    public static final String DEAD_LETTERED = "reservations.messaging.dead-lettered";

    private static final String MDC_CORRELATION_ID = "correlationId";

    /**
     * The types this consumer knows, plus the sentinel.
     *
     * <p>It is the cardinality bound of {@code type}. Without it, the tag was
     * the raw AMQP {@code type} header (that is, a value chosen by whoever
     * publishes) and 200 messages with random types produced 200 series in
     * Prometheus. A cardinality bomb that a third party can trigger, and that
     * also goes off right when the flood arrives and monitoring is the only
     * thing left standing.
     *
     * <p>The set validated by {@code ProcessReservationEventService} is
     * duplicated here instead of shared: that vocabulary belongs to the
     * application and this class is the edge. What keeps them aligned is the
     * cardinality test, not an import.
     */
    private static final Set<String> KNOWN_TYPES = Set.of(
            "reservation.created", "reservation.confirmed",
            "reservation.modified", "reservation.cancelled");

    /** Tag value for any type outside the vocabulary. */
    private static final String OTHER_TYPE = "other";

    /** The same format that {@code CorrelationIdFilter} accepts from the client. */
    private static final Pattern ACCEPTED_CORRELATION_ID = Pattern.compile("[A-Za-z0-9_-]{8,64}");

    private final ProcessReservationEventUseCase processEvent;
    private final InboundEnvelopeParser parser;
    private final RabbitTemplate rabbitTemplate;
    private final int maxAttempts;
    private final Duration initialDelay;
    private final Duration maxDelay;
    private final MeterRegistry registry;

    public ReservationEventListener(
            ProcessReservationEventUseCase processEvent,
            InboundEnvelopeParser parser,
            RabbitTemplate rabbitTemplate,
            int maxAttempts,
            Duration initialDelay,
            Duration maxDelay,
            MeterRegistry registry) {
        this.processEvent = Objects.requireNonNull(processEvent);
        this.parser = Objects.requireNonNull(parser);
        this.rabbitTemplate = Objects.requireNonNull(rabbitTemplate);
        this.initialDelay = Objects.requireNonNull(initialDelay);
        this.maxDelay = Objects.requireNonNull(maxDelay);
        this.registry = Objects.requireNonNull(registry);
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be at least 1");
        }
        this.maxAttempts = maxAttempts;
    }

    /**
     * Returning normally means acknowledging. An exception is never
     * propagated: the fate of the message is decided here explicitly, and
     * letting it bubble up would delegate that decision to the container
     * configuration, where it is invisible.
     */
    @RabbitListener(queues = MessagingTopology.CONSUMER_QUEUE, id = "reservation-events")
    public void onMessage(Message message) {
        int attempt = attemptOf(message);
        // The MDC is set BEFORE parsing, from the AMQP properties. Audit
        // finding 12: the most severe record of the consumer (the ERROR for
        // the unreadable message) could not carry a correlationId by
        // construction, because it was written before touching the MDC and the
        // envelope could not be parsed. The way out was already there:
        // `message.getMessageProperties()` has the AMQP correlationId even if
        // the body is garbage, just as `InboundEnvelopeParser` already uses the
        // messageId and the type from the properties as a fallback.
        Map<String, String> previousMdc = MDC.getCopyOfContextMap();
        String amqpCorrelationId =
                acceptedCorrelationId(message.getMessageProperties().getCorrelationId());
        if (amqpCorrelationId != null) {
            MDC.put(MDC_CORRELATION_ID, amqpCorrelationId);
        }

        InboundEvent event;
        try {
            event = parser.parse(message);
        } catch (UnprocessableEventException e) {
            // It cannot even be identified: there is no messageId to
            // deduplicate with, nor any point in retrying.
            try {
                log.atError()
                        .addKeyValue(LogFields.EVENT, LogFields.CONSUMER_DEAD_LETTERED)
                        .addKeyValue(LogFields.REASON, "unreadable")
                        .addKeyValue(LogFields.ATTEMPT, attempt)
                        .addKeyValue(LogFields.EXCEPTION_CLASS, Throwables.classOf(e))
                        .addKeyValue("detail", Throwables.reasonOf(e))
                        .log("Unreadable message: sent to the consumer dead letter");
                toDeadLetter(message, attempt, "unreadable: " + e.getMessage());
            } finally {
                MdcTaskDecorator.restore(previousMdc);
            }
            return;
        }

        // The envelope is the contract and wins over the AMQP properties,
        // which are its mirror. Only here can we know the real id.
        boolean correlated = event.correlationId() != null;
        if (correlated) {
            MDC.put(MDC_CORRELATION_ID, event.correlationId());
        }
        try {
            EventProcessingOutcome outcome = processEvent.process(event);
            count(CONSUMED, event.type(), outcome.name().toLowerCase(java.util.Locale.ROOT));
            if (outcome == EventProcessingOutcome.APPLIED_OUT_OF_ORDER) {
                count(OUT_OF_ORDER, event.type(), "applied");
            }
        } catch (UnprocessableEventException e) {
            log.atError()
                    .addKeyValue(LogFields.EVENT, LogFields.CONSUMER_DEAD_LETTERED)
                    .addKeyValue(LogFields.EVENT_TYPE, event.type())
                    .addKeyValue(LogFields.SUBJECT, event.subject())
                    .addKeyValue(LogFields.MESSAGE_ID, event.messageId())
                    .addKeyValue(LogFields.REASON, "unprocessable")
                    .addKeyValue(LogFields.ATTEMPT, attempt)
                    .addKeyValue(LogFields.EXCEPTION_CLASS, Throwables.classOf(e))
                    .addKeyValue("detail", Throwables.reasonOf(e))
                    .log("Unprocessable message: sent to the consumer dead letter");
            toDeadLetter(message, attempt, e.getMessage());
        } catch (RuntimeException e) {
            // The CLASS of the exception and not its `toString()`. The comment
            // that was here promised "goes without the body and with the
            // identifiers" and the next line wrote the full message, which in
            // a JPA or PostgreSQL error carries the bound values (that is, the
            // payload the comment claimed to exclude, finding 4). The reason
            // is redacted; the full detail travels in the dead letter header,
            // which is our broker and not the logging SaaS.
            boolean lastRound = attempt + 1 >= maxAttempts;
            log.atWarn()
                    .addKeyValue(LogFields.EVENT, LogFields.CONSUMER_RETRY)
                    .addKeyValue(LogFields.EVENT_TYPE, event.type())
                    .addKeyValue(LogFields.SUBJECT, event.subject())
                    .addKeyValue(LogFields.MESSAGE_ID, event.messageId())
                    .addKeyValue(LogFields.ATTEMPT, attempt + 1)
                    .addKeyValue(LogFields.MAX_ATTEMPTS, maxAttempts)
                    .addKeyValue(LogFields.OUTCOME, lastRound ? "exhausted" : "retrying")
                    .addKeyValue(LogFields.EXCEPTION_CLASS, Throwables.rootClassOf(e))
                    .addKeyValue(LogFields.REASON, Throwables.reasonOf(e))
                    .log("Transient failure processing the message");
            if (lastRound) {
                log.atError()
                        .addKeyValue(LogFields.EVENT, LogFields.CONSUMER_DEAD_LETTERED)
                        .addKeyValue(LogFields.EVENT_TYPE, event.type())
                        .addKeyValue(LogFields.SUBJECT, event.subject())
                        .addKeyValue(LogFields.MESSAGE_ID, event.messageId())
                        .addKeyValue(LogFields.REASON, "attempts_exhausted")
                        .addKeyValue(LogFields.MAX_ATTEMPTS, maxAttempts)
                        .addKeyValue(LogFields.EXCEPTION_CLASS, Throwables.rootClassOf(e))
                        .log("Retry rounds exhausted: sent to the consumer dead letter");
                toDeadLetter(message, attempt, "exhausted the %d retry rounds: %s".formatted(maxAttempts, e));
            } else {
                toRetry(message, attempt);
            }
        } finally {
            // The previous MDC is restored instead of removing the key: the
            // container reuses the thread between messages, and with `remove`
            // the correlation of the next one depended on its envelope
            // carrying its own. Same reason as in the relay (finding 10).
            MdcTaskDecorator.restore(previousMdc);
        }
    }

    /**
     * The correlation id from the AMQP properties, if it matches the format.
     *
     * <p>It is validated with the same pattern that {@code CorrelationIdFilter}
     * applies to the client header, and for the same reason: the value ends up
     * in the MDC and from there in every log line, so whoever publishes to the
     * queue would be writing into our logs. A value that does not match is
     * silently discarded; the message is processed anyway, just without an id.
     */
    private static String acceptedCorrelationId(String claimed) {
        return claimed != null && ACCEPTED_CORRELATION_ID.matcher(claimed).matches() ? claimed : null;
    }

    /**
     * To the wait queue. When its TTL expires it leaves through its DLX to the
     * reinjection exchange, which is bound to the main queue.
     */
    private void toRetry(Message message, int attempt) {
        MessageProperties properties = message.getMessageProperties();
        properties.setHeader(MessagingTopology.ATTEMPT_HEADER, attempt + 1);
        // The wait uses the message expiration and not a fixed queue TTL, and
        // that fixes two things at once.
        //
        // It grows: with a fixed 30 s wait, five rounds are 150 s and a
        // consumer outage longer than two and a half minutes drains the queue
        // to the dead letter in bulk. With exponential backoff, the same five
        // rounds cover minutes.
        //
        // And it has jitter: without it, all the messages that failed together
        // come back TOGETHER, exactly 30 s later, against a target that is
        // still down. Drawing from the top quarter spreads them out without
        // any of them waiting much longer than its share, which is what
        // bounds the head-of-line blocking of a single wait queue.
        properties.setExpiration(String.valueOf(retryDelay(attempt).toMillis()));
        // 'x-death' is removed before reinjecting: if it stays, the
        // x-delivery-limit of the quorum queue counts the deliveries of
        // previous rounds and the message dies before exhausting its retries.
        properties.getHeaders().remove("x-death");
        rabbitTemplate.send(MessagingTopology.RETRY_EXCHANGE, "", message);
    }

    private void toDeadLetter(Message message, int attempt, String reason) {
        MessageProperties properties = message.getMessageProperties();
        properties.setHeader(MessagingTopology.ATTEMPT_HEADER, attempt);
        properties.setHeader(MessagingTopology.DEAD_LETTER_REASON_HEADER, truncate(reason));
        properties.getHeaders().remove("x-death");
        // Without this, the message reaches the dead letter with the expiration
        // of its last retry round and disappears from there on its own: the
        // dead letter is for inspecting and resending, not for expiring.
        properties.setExpiration(null);
        rabbitTemplate.send(MessagingTopology.DLQ_EXCHANGE, "", message);
        count(DEAD_LETTERED, properties.getType(), "consumer");
    }

    /**
     * Wait before round {@code attempt + 1}: exponential with a cap and with
     * jitter over the last quarter.
     */
    Duration retryDelay(int attempt) {
        long millis = initialDelay.toMillis();
        for (int i = 0; i < attempt && millis < maxDelay.toMillis(); i++) {
            millis *= 2;
        }
        long capped = Math.min(millis, maxDelay.toMillis());
        long floor = Math.max(1L, capped * 3 / 4);
        return Duration.ofMillis(floor + ThreadLocalRandom.current().nextLong(capped - floor + 1));
    }

    private static int attemptOf(Message message) {
        Object header = message.getMessageProperties().getHeaders().get(MessagingTopology.ATTEMPT_HEADER);
        return header instanceof Number number ? number.intValue() : 0;
    }

    /**
     * Increments a counter with the <b>validated</b> type.
     *
     * <p>{@link #boundedType(String)} is what prevents the publisher from
     * choosing the tag. It is applied to all three counters and not only to
     * the dead letter one: the duplicate path claims the message
     * ({@code ProcessReservationEventService}) <b>before</b> validating against
     * the vocabulary, so `consumed` shared the same risk through another
     * door.
     */
    private void count(String metric, String type, String result) {
        Counter.builder(metric)
                .tags(Tags.of("type", boundedType(type), "result", result))
                .register(registry)
                .increment();
    }

    /** The type if it is in the vocabulary; {@code other} otherwise. */
    private static String boundedType(String type) {
        if (type == null || type.isBlank()) {
            return OTHER_TYPE;
        }
        String normalized = LogSanitizer.sanitize(type, 64).toLowerCase(Locale.ROOT);
        return KNOWN_TYPES.contains(normalized) ? normalized : OTHER_TYPE;
    }

    /** The header is not the place for a stack trace. */
    private static String truncate(String reason) {
        if (reason == null) {
            return "no reason";
        }
        return reason.length() <= 300 ? reason : reason.substring(0, 297) + "...";
    }
}
