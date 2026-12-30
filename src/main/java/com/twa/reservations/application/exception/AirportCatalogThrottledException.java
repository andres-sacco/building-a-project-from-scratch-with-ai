package com.twa.reservations.application.exception;

/**
 * The catalog responded {@code 429}: it is explicitly asking us to slow down.
 *
 * <p>It is a case of {@link AirportCatalogUnavailableException} (it goes out as
 * the same {@code 503} with {@code Retry-After}, and
 * <em>stale-while-error</em> treats it the same way) but it is kept apart for a
 * concrete reason: <strong>it counts for the circuit and it is not
 * retried</strong>. Retrying a {@code 429} means disobeying the provider and
 * making its saturation worse; counting it is what makes the circuit open and
 * actually stop the traffic.
 *
 * <p>Being an application-layer exception and not an infrastructure one is
 * what lets us make that decision without any service importing the
 * resilience library: the rule lives in the failure classifier, which is
 * infrastructure, and relies only on the type.
 */
public class AirportCatalogThrottledException extends AirportCatalogUnavailableException {

    public AirportCatalogThrottledException(String message) {
        super(message);
    }

    public AirportCatalogThrottledException(String message, Throwable cause) {
        super(message, cause);
    }
}
