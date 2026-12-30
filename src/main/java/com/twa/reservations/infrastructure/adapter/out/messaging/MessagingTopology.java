package com.twa.reservations.infrastructure.adapter.out.messaging;

/**
 * Topology names, in a single place.
 *
 * <p>They are in infrastructure and not in business configuration because they
 * are the operational contract with the broker. The only thing the producer
 * <em>needs</em> to know is the exchange: the queues belong to the consumer, and
 * they are declared here only so that {@code docker compose up} leaves the flow
 * working end to end.
 */
public final class MessagingTopology {

    /**
     * Topic exchange the relay publishes to.
     *
     * <p>An exchange and not a queue: the producer names no recipient and does
     * not know whether there are one, three or none. A direct queue would do
     * exactly the same today and would force changing this code the day a
     * second interested party shows up.
     */
    public static final String EVENTS_EXCHANGE = "reservations.events";

    /** Consumer work queue. */
    public static final String CONSUMER_QUEUE = "notifications.reservation-events";

    /**
     * Retry wait queue. It has no consumer: the TTL sends messages back on its
     * own through its DLX.
     *
     * <p>The backoff lives in the TTL of this queue and not in a consumer
     * {@code sleep}: sleeping inside the handler holds the channel and stalls
     * the healthy messages that came behind the poison one.
     */
    public static final String RETRY_QUEUE = CONSUMER_QUEUE + ".retry";

    /** Consumer dead letter: what could not be processed. */
    public static final String DLQ = CONSUMER_QUEUE + ".dlq";

    /** Fanout to the wait queue. */
    public static final String RETRY_EXCHANGE = "notifications.retry";

    /** Fanout bound to the main queue: messages that waited come back through here. */
    public static final String REQUEUE_EXCHANGE = "notifications.requeue";

    /** Fanout to the DLQ. */
    public static final String DLQ_EXCHANGE = "notifications.dlq";

    /**
     * Consumer binding.
     *
     * <p>{@code reservation.*} and never {@code reservation.#}: in a topic
     * exchange {@code *} matches exactly one word, and that is what keeps a
     * future major version ({@code reservation.created.v2}) from reaching old
     * consumers. With {@code #} they would get v1 and v2 and duplicate
     * everything.
     */
    public static final String CONSUMER_BINDING = "reservation.*";

    /** Header with the current retry round. */
    public static final String ATTEMPT_HEADER = "x-attempt";

    /** Header with the reason the message ended up in the DLQ. */
    public static final String DEAD_LETTER_REASON_HEADER = "x-dead-letter-reason";

    /** Header with the entity the message refers to (the reservation id). */
    public static final String SUBJECT_HEADER = "x-subject";

    public static final String SCHEMA_VERSION_HEADER = "x-schema-version";
    public static final String SEQUENCE_HEADER = "x-sequence";

    private MessagingTopology() {}
}
