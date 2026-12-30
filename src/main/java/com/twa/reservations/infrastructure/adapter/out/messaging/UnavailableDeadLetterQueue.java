package com.twa.reservations.infrastructure.adapter.out.messaging;

import java.util.List;

/**
 * Consumer dead letter when there is no broker.
 *
 * <p>It returns {@code -1} and not {@code 0} on purpose: a zero would say
 * "there are no dead messages", which is a statement this object cannot make.
 * What it says is "I don't know", and that difference matters on a dashboard
 * with an alert on {@code > 0}.
 */
public class UnavailableDeadLetterQueue implements DeadLetterQueue {

    @Override
    public long depth() {
        return -1L;
    }

    @Override
    public List<DeadLetter> peek(int limit) {
        return List.of();
    }

    @Override
    public int replay(int max) {
        throw new IllegalStateException(
                "Messaging is turned off (reservations.messaging.enabled=false): there is no DLQ to reprocess");
    }
}
