package com.twa.reservations.infrastructure.adapter.out.messaging;

import com.twa.reservations.application.outbox.OutboxMessage;
import com.twa.reservations.application.port.out.EventPublisherPort;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fallback publisher: writes a line and returns.
 *
 * <p><strong>It is not a concession, it is the same pattern as the catalog stub
 * and the in-memory cache:</strong> it is what keeps {@code mvn test} and
 * {@code mvn spring-boot:run} from depending on a container. It is enabled with
 * {@code reservations.messaging.enabled=false}.
 *
 * <p>The risk is concrete and named: that someone leaves it on where it does
 * not belong, because it marks messages as dispatched without publishing them.
 * That is why it warns on every startup (see {@code MessagingConfiguration}) and
 * why it logs at {@code WARN} and not at {@code DEBUG}: a log nobody reads is a
 * mitigation that does not mitigate.
 *
 * <p>What it does <b>not</b> do, on purpose: write the notification text. The
 * adapter it replaced built the message with a {@code switch} over the four
 * events, and writing text was never this service's job: it belongs to the
 * owner of the templates and the channel. The exhaustive {@code switch} is kept
 * where it belongs, in {@link DomainEventPayloadMapper}.
 */
public class LoggingEventPublisher implements EventPublisherPort {

    private static final Logger log = LoggerFactory.getLogger(LoggingEventPublisher.class);

    private final String source;

    public LoggingEventPublisher(String source) {
        this.source = Objects.requireNonNull(source, "Source is required");
    }

    @Override
    public void publish(OutboxMessage message) {
        Objects.requireNonNull(message, "Message is required");

        // Two levels, and the split is not cosmetic. INFO/WARN keeps the
        // operational trace (which type, on which reservation, with which id),
        // which identifies nobody outside our database. The payload carries
        // route and travel date, which tied to a user are personal data: it
        // goes to DEBUG, turned off in production, where these logs end up in
        // an observability SaaS.
        log.warn(
                "[messaging OFF] nothing is published: type={} subject={} messageId={} sequence={} source={}",
                message.type(),
                message.subject(),
                message.id(),
                message.sequence(),
                source);
        log.debug("[messaging OFF] messageId={} payload={}", message.id(), message.payload());
    }
}
