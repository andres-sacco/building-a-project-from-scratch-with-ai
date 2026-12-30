package com.twa.reservations.application.exception;

/**
 * Root of the failures when querying the airport master data.
 *
 * <p>It lives in the application layer, and not in the adapter, because it is
 * part of the contract of the {@code AirportCatalogPort} port: whoever depends
 * on the port has to be able to tell "the master data said it does not exist"
 * from "I could not ask it", without learning that there is HTTP on the other
 * side.
 *
 * <p>There are two subtypes and the difference is operational, not cosmetic:
 *
 * <ul>
 *   <li>{@link AirportCatalogUnavailableException}: <em>transient</em>. The
 *       provider is down or is throttling us; the same request may work in a
 *       few seconds.</li>
 *   <li>{@link AirportCatalogIntegrationException}: <em>defect</em>. The
 *       credential, the URL or the contract are wrong on our side; repeating
 *       the request will fail the same way and what is needed is a change.</li>
 * </ul>
 */
public abstract class AirportCatalogException extends ApplicationException {

    protected AirportCatalogException(String message) {
        super(message);
    }

    protected AirportCatalogException(String message, Throwable cause) {
        super(message, cause);
    }
}
