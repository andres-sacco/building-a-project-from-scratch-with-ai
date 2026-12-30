package com.twa.reservations.application.exception;

/**
 * The airport master data responded, but the integration is broken: a 4xx
 * that is not a 404 (expired credential, no permissions, malformed request) or
 * a body that does not match the published contract.
 *
 * <p>It is a defect, ours or the provider's, not a passing failure: that is why
 * it is logged with the status and an excerpt of the body, and goes out as a
 * generic 500. There is nothing the API client can fix by retrying.
 */
public class AirportCatalogIntegrationException extends AirportCatalogException {

    public AirportCatalogIntegrationException(String message) {
        super(message);
    }

    public AirportCatalogIntegrationException(String message, Throwable cause) {
        super(message, cause);
    }
}
