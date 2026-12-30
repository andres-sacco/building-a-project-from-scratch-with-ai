package com.twa.reservations.application.port.in;

/** What the use case did with the received message. */
public enum EventProcessingOutcome {

    /** First time it is seen: it was applied and left its effect. */
    APPLIED,

    /**
     * It was already applied: nothing was done. The adapter acknowledges it
     * anyway.
     *
     * <p>It is the normal case, not the exception: delivery is at-least-once.
     */
    DUPLICATE,

    /**
     * It was applied, and it also arrived out of order with respect to what
     * was already applied for that reservation.
     *
     * <p>It is applied <b>anyway</b> and recorded as an anomaly. The
     * alternative (discarding it for carrying a lower {@code sequence}) looks
     * tidy and erases legitimate events: a creation that was delayed 30 s in
     * the retry and arrives after its confirmation is a creation the user never
     * receives, and nobody finds out, because for the broker the message was
     * processed fine. A late notification is worse than a timely one and much
     * better than one silently discarded.
     */
    APPLIED_OUT_OF_ORDER
}
