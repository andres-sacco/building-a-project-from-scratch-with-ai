package com.twa.reservations.infrastructure.adapter.out.outbox;

import com.twa.reservations.application.outbox.OutboxFailure;
import com.twa.reservations.application.outbox.OutboxMessage;
import com.twa.reservations.application.port.out.EventOutboxPort;
import com.twa.reservations.domain.event.DomainEvent;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.util.Collection;
import java.util.List;
import java.util.Objects;

/**
 * Decorator that publishes the pace of the outbox.
 *
 * <p>An outbox nobody measures is worse than a cache nobody measures: here you
 * do not lose speed, you lose notifications. Without these series none of the
 * operational questions can be answered (how many are pending, how long the
 * oldest one has been stuck, how many died), and that is exactly why a hot
 * retry loop and a silent dead letter are <em>invisible</em>: the system looks
 * just as healthy with an empty queue as with a stuck one.
 *
 * <p>Series it publishes:
 * <ul>
 *   <li>{@code reservations.outbox.enqueued}: enqueued facts;</li>
 *   <li>{@code reservations.outbox.claimed}: claimed by the relay;</li>
 *   <li>{@code reservations.outbox.dispatched}: published successfully;</li>
 *   <li>{@code reservations.outbox.failed} with {@code failure=transient|permanent}:
 *       the failure rate and, above all, its nature. A spike of
 *       {@code permanent} is a payload problem and one of {@code transient} is
 *       a broker problem. They are fixed in different places;</li>
 *   <li>{@code reservations.outbox.deferred}: messages postponed so as not to
 *       jump ahead of the order of their reservation.</li>
 * </ul>
 *
 * <p>The <em>gauges</em> (pending, lag, dead letter) are not here: they are
 * read from the table in {@link OutboxMetrics}, because their value is the
 * state shared by all instances and not what this one did.
 *
 * <p>It is a decorator and not instrumentation inside the adapter for the same
 * reason as with the cache: the decision stays visible in the wiring and each
 * piece can be tested without the other.
 */
public final class MeteredEventOutbox implements EventOutboxPort {

    public static final String ENQUEUED = "reservations.outbox.enqueued";
    public static final String CLAIMED = "reservations.outbox.claimed";
    public static final String DISPATCHED = "reservations.outbox.dispatched";
    public static final String FAILED = "reservations.outbox.failed";
    public static final String DEFERRED = "reservations.outbox.deferred";

    private final EventOutboxPort delegate;
    private final Counter enqueued;
    private final Counter claimed;
    private final Counter dispatched;
    private final Counter transientFailures;
    private final Counter permanentFailures;
    private final Counter deferred;

    public MeteredEventOutbox(EventOutboxPort delegate, MeterRegistry registry) {
        this.delegate = Objects.requireNonNull(delegate, "Delegate is required");
        Objects.requireNonNull(registry, "Meter registry is required");

        this.enqueued = Counter.builder(ENQUEUED)
                .description("Facts enqueued in the outbox, in the use case transaction")
                .register(registry);
        this.claimed = Counter.builder(CLAIMED)
                .description("Messages claimed by the relay for publishing")
                .register(registry);
        this.dispatched = Counter.builder(DISPATCHED)
                .description("Messages published with confirmation from the destination")
                .register(registry);
        this.transientFailures = Counter.builder(FAILED)
                .tags(Tags.of("failure", "transient"))
                .description("Retryable publishing failures")
                .register(registry);
        this.permanentFailures = Counter.builder(FAILED)
                .tags(Tags.of("failure", "permanent"))
                .description("Publishing failures that go to the dead letter without retries")
                .register(registry);
        this.deferred = Counter.builder(DEFERRED)
                .description("Messages postponed so as not to jump ahead of the order of their reservation")
                .register(registry);
    }

    @Override
    public void enqueue(Collection<DomainEvent> events) {
        delegate.enqueue(events);
        enqueued.increment(events.size());
    }

    @Override
    public List<OutboxMessage> pollPending(int maxMessages) {
        List<OutboxMessage> messages = delegate.pollPending(maxMessages);
        claimed.increment(messages.size());
        return messages;
    }

    @Override
    public List<OutboxMessage> pollProbe() {
        List<OutboxMessage> messages = delegate.pollProbe();
        claimed.increment(messages.size());
        return messages;
    }

    @Override
    public void markDispatched(String messageId) {
        delegate.markDispatched(messageId);
        dispatched.increment();
    }

    @Override
    public void markFailed(String messageId, String error, OutboxFailure failure) {
        delegate.markFailed(messageId, error, failure);
        if (failure == OutboxFailure.PERMANENT) {
            permanentFailures.increment();
        } else {
            transientFailures.increment();
        }
    }

    @Override
    public void release(Collection<String> messageIds) {
        delegate.release(messageIds);
        deferred.increment(messageIds.size());
    }
}
