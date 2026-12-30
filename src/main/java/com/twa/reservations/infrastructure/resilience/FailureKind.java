package com.twa.reservations.infrastructure.resilience;

/**
 * What kind of failure an exception is, from the point of view of the
 * resilience policy. It is the only dimension the circuit looks at.
 */
public enum FailureKind {

    /**
     * The problem is on the provider's side and may have resolved itself: 5xx,
     * timeout, connection refused, broker {@code nack}, any Lettuce error.
     * <strong>It counts for the circuit.</strong>
     */
    TRANSIENT,

    /**
     * The same request is going to give the same result until someone changes
     * something: expired credential, body out of contract, missing binding, a
     * bug of ours. <strong>It does not count and it is not retried.</strong>
     *
     * <p>Not counting it is not a concession: an open circuit <em>hides</em> a
     * permanent failure behind a generic 503 and delays the diagnosis of the
     * only case no automatic mechanism resolves.
     */
    PERMANENT,

    /**
     * We rejected it, not the provider: circuit open, itinerary budget
     * exhausted. <strong>It does not count</strong> (the circuit does not
     * count its own rejections) <strong>and it is not retried</strong>.
     */
    SHED
}
