package com.twa.reservations.application.exception;

/**
 * The airport master data could not be queried because of a transient
 * failure: a 5xx response, a 429 (we are being throttled) or a network error.
 *
 * <p>It is kept apart from {@link AirportCatalogIntegrationException} because
 * here there is nothing wrong with the request: it goes out as a 503 with
 * {@code Retry-After}, which is the only honest answer (the client can try
 * again and it makes sense to do so). Returning 400 "unknown airport" when in
 * fact we could not ask would be lying to it.
 */
public class AirportCatalogUnavailableException extends AirportCatalogException {

    public AirportCatalogUnavailableException(String message) {
        super(message);
    }

    public AirportCatalogUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
