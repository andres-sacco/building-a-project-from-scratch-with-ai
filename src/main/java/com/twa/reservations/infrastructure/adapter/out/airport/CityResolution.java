package com.twa.reservations.infrastructure.adapter.out.airport;

import java.util.Objects;

/**
 * What could be found out about a city. Three outcomes and not two: the
 * difference between "it does not exist" and "I could not find out" is what
 * separates a {@code 400 UNKNOWN_AIRPORT} (which tells the user to fix
 * something) from a retryable {@code 503}.
 *
 * <p>It is an infrastructure type and does not cross the port: what goes to
 * the application is the set of unknown codes, or an exception. It exists so
 * that resolution can be <strong>per city</strong>: with a single exception for
 * the whole itinerary, a failure on the seventh city would bring down the six
 * that had been resolved and the fallback would have nothing to hold on to.
 */
public record CityResolution(Status status, String reason) {

    public enum Status {
        /** The catalog knows it. */
        EXISTS,
        /** The catalog answered that it does not exist: {@code 404} or empty {@code 200}. */
        ABSENT,
        /** It could not be found out. The reason goes in {@link #reason()} and ends up in the metric. */
        UNAVAILABLE
    }

    public CityResolution {
        Objects.requireNonNull(status, "Status is required");
    }

    private static final CityResolution EXISTS = new CityResolution(Status.EXISTS, null);
    private static final CityResolution ABSENT = new CityResolution(Status.ABSENT, null);

    /** It is not called {@code exists()} so it does not clash with the accessor below. */
    public static CityResolution present() {
        return EXISTS;
    }

    public static CityResolution absent() {
        return ABSENT;
    }

    public static CityResolution unavailable(String reason) {
        return new CityResolution(Status.UNAVAILABLE, reason == null ? "unknown" : reason);
    }

    public static CityResolution of(boolean exists) {
        return exists ? EXISTS : ABSENT;
    }

    public boolean isKnown() {
        return status != Status.UNAVAILABLE;
    }

    public boolean exists() {
        return status == Status.EXISTS;
    }
}
