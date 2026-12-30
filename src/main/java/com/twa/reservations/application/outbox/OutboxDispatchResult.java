package com.twa.reservations.application.outbox;

/**
 * Result of one run of the outbox dispatcher.
 *
 * @param dispatched messages published successfully
 * @param failed     messages that failed; they stay to be retried or in the dead letter
 * @param deferred   messages that were not attempted because an earlier message of
 *                   the <b>same reservation</b> failed in this batch. They are not a
 *                   failure: they go back to the pending state without using up an
 *                   attempt, so that a "your reservation was cancelled" does not go
 *                   out before its creation
 */
public record OutboxDispatchResult(int dispatched, int failed, int deferred) {

    public static final OutboxDispatchResult EMPTY = new OutboxDispatchResult(0, 0, 0);

    public int total() {
        return dispatched + failed + deferred;
    }
}
