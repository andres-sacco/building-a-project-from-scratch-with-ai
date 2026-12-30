package com.twa.reservations.application.port.out;

import com.twa.reservations.application.outbox.OutboxFailure;
import com.twa.reservations.application.outbox.OutboxMessage;
import com.twa.reservations.domain.event.DomainEvent;
import java.util.Collection;
import java.util.List;

/**
 * Outbound port to the event outbox storage.
 *
 * <p>Kept apart from {@link EventPublisherPort} on purpose: one stores the
 * fact (fast, local, transactional) and the other publishes it outside (slow,
 * remote, fallible). That separation is what decouples reservations from the
 * destination, and it is also what keeps a broker outage from taking down the
 * service: events pile up here and go out when the broker comes back.
 */
public interface EventOutboxPort {

    /**
     * Enqueues the events to publish them later.
     *
     * <p>It runs in the same transaction as the write of the reservation: if
     * the reservation is not saved, neither is the event. It holds both ways,
     * and the reverse way is the harder one to see: without this guarantee, two
     * concurrent confirmations where one loses the optimistic conflict leave
     * <em>two</em> events and the user receives two notices for a single
     * confirmation.
     */
    void enqueue(Collection<DomainEvent> events);

    /**
     * <b>Claims</b> up to {@code maxMessages} eligible messages and returns
     * them.
     *
     * <p>Claim, not just read: the implementation marks the messages as taken
     * before returning them, so that two concurrent dispatchers (several
     * instances, or the {@code @Scheduled} one and the replay from the
     * management endpoint) never receive the same message. In PostgreSQL that
     * is {@code SELECT ... FOR UPDATE SKIP LOCKED} plus the state change in the
     * same statement.
     *
     * <p>Eligible means: pending <b>and</b> with its retry wait expired. A
     * message that has just failed does not come back in the next run.
     *
     * <p>Messages come sorted by {@code sequence}, and the claim has a
     * <em>lease</em>: if the process dies between the claim and the
     * publication, the message becomes eligible again when it expires.
     */
    List<OutboxMessage> pollPending(int maxMessages);

    /** Marks the message as published successfully. */
    void markDispatched(String messageId);

    /**
     * Records a failed attempt.
     *
     * <p>With {@link OutboxFailure#TRANSIENT} it schedules the next attempt
     * with exponential backoff and jitter, and only gives it up as dead when
     * the attempts run out or the configured time ceiling is exceeded. With
     * {@link OutboxFailure#PERMANENT} it puts it in the dead letter right
     * away: insisting with a payload that does not serialize wears out the
     * dispatcher without changing the result.
     */
    void markFailed(String messageId, String error, OutboxFailure failure);

    /**
     * Returns claimed messages to the pending state <b>without counting them
     * as an attempt</b>.
     *
     * <p>The dispatcher uses it with the messages it decided not to send in
     * this batch because another message of the same reservation failed: they
     * did not fail, so using up an attempt on them would bring them closer to
     * the dead letter because of someone else's problem.
     */
    void release(Collection<String> messageIds);

    /**
     * Claims <strong>one</strong> pending message, chosen at random, to use it
     * as a probe call against a destination believed to be down.
     *
     * <p>At random and not the oldest, which is what
     * {@link #pollPending(int)} would return. The probe of a half-open circuit
     * fires again and again during the whole outage, and if it always took the
     * same message (the oldest) it would always be the same one taking the
     * risk. With a small backlog, that message is also the one that matters
     * most: the {@code reservation.created} of the oldest reservation.
     *
     * <p>Whoever uses it has to return the message with {@link #release} if
     * the probe fails: a probe is not a delivery attempt and cannot use one
     * up.
     *
     * @return a list of 0 or 1 messages
     */
    List<OutboxMessage> pollProbe();
}
