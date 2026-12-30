package com.twa.reservations.infrastructure.logging;

/**
 * The log vocabulary: field names and event names.
 *
 * <p>It exists for a concrete, measurable reason: the audit found 97 calls to
 * {@code log.*} with the data interpolated inside the message and <b>one
 * message format per line</b>. Filtering by city, by dependency or by
 * reservation id required a different regular expression for each one. With
 * the data in a field, the query is a single one and it survives someone
 * rewording the message.
 *
 * <p>They are constants and not an enum because the consumer of these values
 * is {@code addKeyValue(String, Object)}: an enum would force a
 * {@code .name()} on every call without buying anything. What having them
 * here does buy is that the schema test can walk the vocabulary and require,
 * for each {@code event}, the list of mandatory fields.
 *
 * <h2>Why this class lives in infrastructure and the application still uses it</h2>
 * The field names are <b>not</b> the log format: they are the semantic
 * contract. Whether {@code event=reservation.created} ends up being a key of a
 * JSON object, a field of a binary format or nothing is the encoder's
 * decision, configured in {@code logback-spring.xml}. The application layer
 * writes key/value pairs with {@code org.slf4j} and imports neither Logback
 * nor {@code net.logstash}.
 *
 * <p>Even so, {@code application} does <b>not</b> import this class: the
 * ArchUnit rule forbids {@code infrastructure.logging..} from the inside, and
 * breaking it would open the door to the convenient import of
 * {@code StructuredArguments.kv}. The application services repeat the
 * literals, which is the price of the rule; the schema test is what keeps the
 * two lists aligned.
 */
public final class LogFields {

    private LogFields() {}

    // ------------------------------------------------------------------
    // The field to filter on
    // ------------------------------------------------------------------

    /** Stable name of the fact. Closed vocabulary: see the constants below. */
    public static final String EVENT = "event";

    // ------------------------------------------------------------------
    // Event vocabulary (sections 1.3 and 3.1 of the design)
    // ------------------------------------------------------------------

    public static final String HTTP_REQUEST = "http.request";
    public static final String CATALOG_CALL = "catalog.call";
    public static final String CATALOG_FANOUT = "catalog.fanout";
    public static final String CATALOG_RETRY = "catalog.retry";

    public static final String RESERVATION_CREATED = "reservation.created";
    public static final String RESERVATION_CONFIRMED = "reservation.confirmed";
    public static final String RESERVATION_MODIFIED = "reservation.modified";
    public static final String RESERVATION_CANCELLED = "reservation.cancelled";
    public static final String RESERVATION_DUPLICATE = "reservation.duplicate";

    public static final String AUTH_FAILED = "auth.failed";
    public static final String AUTH_DENIED = "auth.denied";
    public static final String RATE_LIMITED = "rate.limited";
    public static final String VERSION_CONFLICT = "reservation.version_conflict";

    public static final String DEGRADED_SERVED = "degraded.served";
    public static final String DEGRADED_EXHAUSTED = "degraded.exhausted";
    public static final String CACHE_DEGRADED = "cache.degraded";
    public static final String CIRCUIT_STATE = "circuit.state";

    public static final String OUTBOX_RELAY_TICK = "outbox.relay.tick";
    public static final String OUTBOX_DISPATCHED = "outbox.dispatched";
    public static final String OUTBOX_DEAD_LETTERED = "outbox.dead_lettered";
    public static final String OUTBOX_REQUEUED = "outbox.requeued";
    public static final String OUTBOX_PURGED = "outbox.purged";
    public static final String MESSAGING_PURGE = "messaging.purge";

    public static final String CONSUMER_APPLIED = "consumer.applied";
    public static final String CONSUMER_DUPLICATE = "consumer.duplicate";
    public static final String CONSUMER_OUT_OF_ORDER = "consumer.out_of_order";
    public static final String CONSUMER_RETRY = "consumer.retry";
    public static final String CONSUMER_DEAD_LETTERED = "consumer.dead_lettered";

    public static final String UNHANDLED_ERROR = "unhandled.error";
    public static final String STARTUP_WIRING = "startup.wiring";

    // ------------------------------------------------------------------
    // Common and contextual fields
    // ------------------------------------------------------------------

    /** MDC key. {@code CorrelationIdFilter} writes it and the relay and the consumer restore it. */
    public static final String CORRELATION_ID = "correlationId";

    /** MDC key with the client IP. It is written only in {@code http.request} and in the audit. */
    public static final String CLIENT_IP = "clientIp";

    /**
     * MDC key with the stable pseudonym of the requester. <b>Never the email.</b>
     * See {@link ActorRef}.
     */
    public static final String ACTOR_REF = "actorRef";

    /** MDC key with the name of the scheduled task. {@link MdcTaskDecorator} sets it. */
    public static final String JOB = "job";

    public static final String JOB_RUN_ID = "job.runId";

    public static final String HTTP_METHOD = "http.method";
    public static final String HTTP_ROUTE = "http.route";
    public static final String HTTP_STATUS = "http.status";
    public static final String DURATION_MS = "duration_ms";
    public static final String ERROR_CODE = "errorCode";
    public static final String DEGRADED = "degraded";

    public static final String DEPENDENCY = "dependency";
    public static final String OPERATION = "operation";
    public static final String OUTCOME = "outcome";
    public static final String REASON = "reason";
    public static final String CITY_CODE = "cityCode";
    public static final String ATTEMPT = "attempt";
    public static final String MAX_ATTEMPTS = "maxAttempts";
    public static final String BACKOFF_MS = "backoff_ms";

    public static final String RESERVATION_ID = "reservationId";
    public static final String USER_ID = "userId";
    public static final String RESERVATION_VERSION = "reservationVersion";
    public static final String EXPECTED_VERSION = "expectedVersion";
    public static final String ITINERARY_ORIGIN = "itinerary.origin";
    public static final String ITINERARY_DESTINATION = "itinerary.destination";
    public static final String PASSENGERS = "passengers";
    public static final String IDEMPOTENCY_KEY = "idempotencyKey";

    public static final String EVENT_TYPE = "eventType";
    public static final String MESSAGE_ID = "messageId";
    public static final String SUBJECT = "subject";
    public static final String SEQUENCE = "sequence";
    public static final String ATTEMPTS = "attempts";

    public static final String DISPATCHED = "dispatched";
    public static final String FAILED = "failed";
    public static final String DEFERRED = "deferred";
    public static final String SKIP_REASON = "skipReason";
    public static final String PURGED = "purged";

    /** Class of the exception. Never its raw message: see {@link Throwables}. */
    public static final String EXCEPTION_CLASS = "exception.class";

    /** The human actor of a manual operation on production data. */
    public static final String ACTOR = "actor";

    public static final String CACHE = "cache";
    public static final String KEY = "key";
    public static final String COUNT = "count";
}
