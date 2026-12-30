package com.twa.reservations.infrastructure.resilience;

/**
 * The full decision about an exception: what it is and what to do with it.
 *
 * <p>There are two axes and not one, because they do not coincide. The case
 * that proves it is the catalog's {@code 429}: it is transient and has to
 * count for the circuit to open, but retrying it means disobeying the provider
 * that just asked us to slow down. With a single boolean ("is it transient?")
 * that row of the design's table cannot be expressed, and it ends up
 * duplicated as a loose {@code if} in the retry.
 */
public record FailureClassification(FailureKind kind, boolean retryable) {

    public static final FailureClassification TRANSIENT_RETRYABLE =
            new FailureClassification(FailureKind.TRANSIENT, true);
    public static final FailureClassification TRANSIENT_NOT_RETRYABLE =
            new FailureClassification(FailureKind.TRANSIENT, false);
    public static final FailureClassification PERMANENT = new FailureClassification(FailureKind.PERMANENT, false);
    public static final FailureClassification SHED = new FailureClassification(FailureKind.SHED, false);

    /** What the circuit asks: only transient failures move its window. */
    public boolean countsForCircuit() {
        return kind == FailureKind.TRANSIENT;
    }
}
