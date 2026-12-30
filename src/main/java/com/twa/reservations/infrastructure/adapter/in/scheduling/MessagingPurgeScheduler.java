package com.twa.reservations.infrastructure.adapter.in.scheduling;

import com.twa.reservations.application.port.out.ProcessedMessagePort;
import com.twa.reservations.infrastructure.adapter.out.outbox.OutboxAdmin;
import com.twa.reservations.infrastructure.config.OutboxProperties;
import com.twa.reservations.infrastructure.logging.LogFields;
import com.twa.reservations.infrastructure.logging.MdcTaskDecorator;
import com.twa.reservations.infrastructure.logging.Throwables;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Daily purge of the two messaging tables.
 *
 * <p>Without this neither of them stops growing, and the damage is gradual:
 * the retained metric shows it long before it hurts. The partial index makes
 * the relay claim cost a function of the queue and not of the history, so
 * what the purge protects is the space and the time of the counts, not the hot
 * path.
 *
 * <h2>Two different windows, and the order matters</h2>
 * Dispatched messages are deleted after {@code retention} days (7 by default).
 * The deduplicated ids are kept <b>longer</b>: as long as a message can be
 * resent from the outbox or from the DLQ, its id has to stay in
 * {@code processed_message}. Purging them with the same window would open
 * exactly the hole deduplication plugs: a replay on day eight would produce a
 * second notice to the user.
 */
@Component
@ConditionalOnProperty(name = "reservations.outbox.purge-enabled", havingValue = "true", matchIfMissing = true)
public class MessagingPurgeScheduler {

    private static final Logger log = LoggerFactory.getLogger(MessagingPurgeScheduler.class);

    /** Margin over the outbox retention. See the class javadoc. */
    private static final Duration DEDUP_MARGIN = Duration.ofDays(7);

    /** Name of the task. It is the value of the {@code job} MDC key. */
    public static final String JOB = "messaging-purge";

    private final OutboxAdmin outbox;
    private final ProcessedMessagePort processedMessages;
    private final OutboxProperties properties;
    private final Clock clock;

    public MessagingPurgeScheduler(
            OutboxAdmin outbox, ProcessedMessagePort processedMessages, OutboxProperties properties, Clock clock) {
        this.outbox = Objects.requireNonNull(outbox);
        this.processedMessages = Objects.requireNonNull(processedMessages);
        this.properties = Objects.requireNonNull(properties);
        this.clock = Objects.requireNonNull(clock);
    }

    @Scheduled(cron = "${reservations.outbox.purge-cron:0 17 3 * * *}")
    public void purge() {
        String runId = MdcTaskDecorator.adopt(JOB);
        long startedAt = System.nanoTime();
        try {
            Instant now = clock.instant();
            int dispatched = outbox.purgeDispatchedBefore(now.minus(properties.retention()));
            int processed = processedMessages.purgeProcessedBefore(
                    now.minus(properties.retention().plus(DEDUP_MARGIN)));
            if (dispatched > 0 || processed > 0) {
                log.atInfo()
                        .addKeyValue(LogFields.EVENT, LogFields.MESSAGING_PURGE)
                        .addKeyValue(LogFields.JOB_RUN_ID, runId)
                        .addKeyValue("purged.dispatched", dispatched)
                        .addKeyValue("purged.deduplicated", processed)
                        .addKeyValue(LogFields.DURATION_MS, (System.nanoTime() - startedAt) / 1_000_000L)
                        .log("Messaging purge");
            }
        } catch (RuntimeException e) {
            // It is not propagated: a purge that fails cannot cancel the next
            // runs of the task.
            log.atError()
                    .addKeyValue(LogFields.EVENT, LogFields.MESSAGING_PURGE)
                    .addKeyValue(LogFields.JOB_RUN_ID, runId)
                    .addKeyValue(LogFields.OUTCOME, "error")
                    .addKeyValue(LogFields.EXCEPTION_CLASS, Throwables.rootClassOf(e))
                    .addKeyValue(LogFields.REASON, Throwables.reasonOf(e))
                    .setCause(e)
                    .log("Error purging the messaging tables");
        }
    }
}
