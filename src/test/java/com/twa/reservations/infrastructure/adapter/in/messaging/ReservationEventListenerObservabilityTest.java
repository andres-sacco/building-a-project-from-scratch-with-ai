package com.twa.reservations.infrastructure.adapter.in.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.twa.reservations.application.port.in.EventProcessingOutcome;
import com.twa.reservations.application.port.in.InboundEvent;
import com.twa.reservations.application.port.in.ProcessReservationEventUseCase;
import com.twa.reservations.infrastructure.logging.LogFields;
import com.twa.reservations.support.ForbiddenPatterns;
import com.twa.reservations.support.LogCapture;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

/**
 * The three consumer findings: the ERROR without correlation, the
 * {@code toString()} of the exception and the cardinality bomb.
 */
@DisplayName("Consumer observability")
class ReservationEventListenerObservabilityTest {

    private static final String KNOWN_CORRELATION_ID = "audit-0000-0001";

    private ProcessReservationEventUseCase useCase;
    private MeterRegistry registry;
    private ReservationEventListener listener;
    private LogCapture logs;

    @BeforeEach
    void setUp() {
        useCase = mock(ProcessReservationEventUseCase.class);
        registry = new SimpleMeterRegistry();
        listener = new ReservationEventListener(
                useCase,
                new InboundEnvelopeParser(new ObjectMapper()),
                mock(RabbitTemplate.class),
                3,
                Duration.ofSeconds(1),
                Duration.ofSeconds(10),
                registry);
        logs = LogCapture.startAt(Level.DEBUG);
    }

    @AfterEach
    void tearDown() {
        logs.close();
    }

    @Test
    @DisplayName("the ERROR for the unreadable message carries the correlationId from the AMQP properties")
    void theUnreadableMessageErrorCarriesTheAmqpCorrelationId() {
        // Finding 12: the MOST SEVERE record of the consumer could not carry a
        // correlationId by construction, because it was written before
        // touching the MDC and the envelope could not be parsed. The way out
        // was already there: the AMQP properties carry it even if the body is
        // garbage, and the parser already uses them as a fallback for the
        // messageId and the type.
        MessageProperties properties = new MessageProperties();
        properties.setCorrelationId(KNOWN_CORRELATION_ID);
        listener.onMessage(new Message("this is not JSON".getBytes(StandardCharsets.UTF_8), properties));

        List<LogCapture.Captured> dead = logs.withEvent(LogFields.CONSUMER_DEAD_LETTERED);
        assertThat(dead).hasSize(1);
        assertThat(dead.get(0).level()).isEqualTo("ERROR");
        assertThat(dead.get(0).mdc(LogFields.CORRELATION_ID))
                .withFailMessage("The ERROR for the unreadable message came out without a correlationId again")
                .isEqualTo(KNOWN_CORRELATION_ID);
    }

    @Test
    @DisplayName("an AMQP correlationId that does not match the format is discarded")
    void aMalformedAmqpCorrelationIdIsIgnored() {
        // The value is chosen by whoever publishes to the queue, just as the
        // header is chosen by the HTTP client: it is validated with the same
        // pattern and for the same reason, because it ends up in the MDC and
        // from there in every log line.
        MessageProperties properties = new MessageProperties();
        properties.setCorrelationId("x\ny");
        listener.onMessage(new Message("garbage".getBytes(StandardCharsets.UTF_8), properties));

        assertThat(logs.withEvent(LogFields.CONSUMER_DEAD_LETTERED))
                .allSatisfy(captured ->
                        assertThat(captured.mdc(LogFields.CORRELATION_ID)).isNull());
    }

    @Test
    @DisplayName("the MDC is left as it was after processing: the container reuses the thread")
    void theMdcIsRestoredAfterEachMessage() {
        org.slf4j.MDC.put(LogFields.CORRELATION_ID, "previous-id");
        try {
            MessageProperties properties = new MessageProperties();
            properties.setCorrelationId(KNOWN_CORRELATION_ID);
            listener.onMessage(new Message("garbage".getBytes(StandardCharsets.UTF_8), properties));

            assertThat(org.slf4j.MDC.get(LogFields.CORRELATION_ID)).isEqualTo("previous-id");
        } finally {
            org.slf4j.MDC.clear();
        }
    }

    @Test
    @DisplayName("a transient failure logs the exception class and not its message")
    void aTransientFailureDoesNotLogTheExceptionMessage() {
        // Finding 4: the comment on the line promised "goes without the body and
        // with the identifiers" and the next line wrote the whole
        // `e.toString()`, which in a JPA or PostgreSQL error carries the bound
        // values; that is, the payload the comment claimed to exclude.
        when(useCase.process(any(InboundEvent.class)))
                .thenThrow(new IllegalStateException("could not insert Detail: Key (email)=(ana.perez@example.com)"));

        listener.onMessage(envelope("reservation.created"));

        assertThat(logs.withEvent(LogFields.CONSUMER_RETRY)).hasSize(1).allSatisfy(captured -> {
            assertThat(captured.field(LogFields.EXCEPTION_CLASS)).isEqualTo("IllegalStateException");
            assertThat(ForbiddenPatterns.firstMatch(captured.allText()))
                    .withFailMessage("The consumer transient failure leaked data again")
                    .isEmpty();
        });
    }

    @Test
    @DisplayName("the 'type' tag is bounded even if the publisher chooses anything")
    void theTypeTagIsBounded() {
        // Finding 16: `reservations.messaging.dead-lettered` was tagged with
        // the raw AMQP `type` header. Unlimited series in Prometheus on demand
        // of anyone who can publish to the queue, and monitoring goes down
        // right when the flood arrives.
        for (int i = 0; i < 200; i++) {
            MessageProperties properties = new MessageProperties();
            properties.setType("type-" + ThreadLocalRandom.current().nextLong());
            listener.onMessage(new Message("garbage".getBytes(StandardCharsets.UTF_8), properties));
        }

        Set<String> types = registry.find(ReservationEventListener.DEAD_LETTERED).counters().stream()
                .map(counter -> counter.getId().getTag("type"))
                .collect(java.util.stream.Collectors.toSet());

        assertThat(types)
                .withFailMessage(
                        "200 messages with a random type created %d series: " + "the publisher chooses the tag",
                        types.size())
                .containsExactly("other");
    }

    @Test
    @DisplayName("a known type keeps its value: the bound does not erase useful information")
    void aKnownTypeKeepsItsValue() {
        when(useCase.process(any(InboundEvent.class))).thenReturn(EventProcessingOutcome.APPLIED);

        listener.onMessage(envelope("reservation.created"));

        assertThat(registry.find(ReservationEventListener.CONSUMED).counters())
                .extracting(counter -> counter.getId().getTag("type"))
                .containsExactly("reservation.created");
    }

    @Test
    @DisplayName("the duplicate path also goes through the bound")
    void theDuplicatePathIsBoundedToo() {
        // `reservations.messaging.consumed` shared the risk through another
        // door: the deduplicator claim runs BEFORE the validation against the
        // vocabulary, so an unknown type that turned out to be a duplicate
        // still reached the tag.
        when(useCase.process(any(InboundEvent.class))).thenReturn(EventProcessingOutcome.DUPLICATE);

        listener.onMessage(envelope("type.invented.by.a.third.party"));

        assertThat(registry.find(ReservationEventListener.CONSUMED).counters())
                .extracting(counter -> counter.getId().getTag("type"))
                .containsExactly("other");
    }

    /** A minimal, valid envelope with the type to test. */
    private static Message envelope(String type) {
        String body = """
                {
                  "messageId": "0b4f1c2e-5b11-4f0d-9a3e-77c0c1d4e210",
                  "type": "%s",
                  "version": 1,
                  "source": "flight-reservations",
                  "subject": "10241",
                  "sequence": 7,
                  "occurredAt": "2026-09-24T14:03:11.402Z",
                  "correlationId": "%s",
                  "data": {"userId": "4471"}
                }
                """.formatted(type, KNOWN_CORRELATION_ID);
        MessageProperties properties = new MessageProperties();
        properties.setType(type);
        return new Message(body.getBytes(StandardCharsets.UTF_8), properties);
    }
}
