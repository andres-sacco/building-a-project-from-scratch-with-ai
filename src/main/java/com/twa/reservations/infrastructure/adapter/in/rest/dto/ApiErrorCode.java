package com.twa.reservations.infrastructure.adapter.in.rest.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.net.URI;
import java.util.Locale;

/**
 * Error codes of the contract.
 *
 * <p>It is the part of the error body clients can program against. The
 * {@code title} and the {@code detail} are text for humans and can change or
 * be translated; the code cannot: removing one is an incompatible change.
 *
 * <p>Each code carries its {@code type}, the URI RFC 7807 uses to identify
 * the problem type.
 */
@Schema(name = "ErrorCode", description = """
                Stable error code. It is the part of the error contract clients can
                program against.

                Clients must tolerate unknown codes (adding a new one is a compatible
                change) and in that case behave according to the HTTP `status`.

                `RESOURCE_NOT_FOUND`, `UNSUPPORTED_REQUEST`, `AIRPORT_CATALOG_UNAVAILABLE`
                and `INTERNAL_ERROR` do not correspond to any business rule: they show up
                when the request does not reach any operation or when something fails on
                the server side. `AIRPORT_CATALOG_UNAVAILABLE` and `RATE_LIMIT_EXCEEDED` are the ones worth
                retrying as is, respecting the `Retry-After` header.""", example = "RESERVATION_NOT_FOUND")
public enum ApiErrorCode {
    VALIDATION_ERROR("Invalid request"),
    UNKNOWN_AIRPORT("Unknown airport"),
    INVALID_ITINERARY("Invalid itinerary"),
    INVALID_PASSENGER("Invalid passenger"),
    INVALID_RESERVATION("Invalid reservation"),
    USER_NOT_FOUND("User not found"),
    RESERVATION_NOT_FOUND("Reservation not found"),
    IDEMPOTENCY_KEY_REUSED("Idempotency key reused"),
    CONCURRENT_UPDATE("Concurrency conflict"),
    RESERVATION_ALREADY_CANCELLED("Reservation already cancelled"),
    RESERVATION_NOT_MODIFIABLE("Reservation not modifiable"),
    ITINERARY_ALREADY_DEPARTED("Itinerary already departed"),
    RESOURCE_NOT_FOUND("Resource not found"),

    /**
     * The Bearer token is missing, expired or does not validate. The detail
     * never says which of the three: telling them apart tells whoever is
     * trying tokens what to fix.
     */
    UNAUTHENTICATED("Unauthenticated"),

    /**
     * The token is valid but not enough. Note that this is <b>not</b> what is
     * returned when asking for someone else's reservation: that responds 404,
     * so that the pair of codes is not a census of the reservations in the
     * system.
     */
    FORBIDDEN("Forbidden"),

    /** The request quota was exceeded. Retryable, respecting {@code Retry-After}. */
    RATE_LIMIT_EXCEEDED("Too many requests"),

    AIRPORT_CATALOG_UNAVAILABLE("Airport master unavailable"),

    /**
     * The integration with the master is broken: expired credential,
     * permissions or a body that does not follow the contract.
     *
     * <p>It has its own code and does not fall into {@code INTERNAL_ERROR}
     * because it is the only failure in the system that <strong>no automatic
     * mechanism resolves</strong>: no retry or fallback fixes an expired API
     * key, a person is needed. A generic code made it indistinguishable from
     * any other defect and delayed the diagnosis precisely in the case where
     * the diagnosis is everything.
     *
     * <p>It is still {@code 500} and not {@code 503}: it is not retryable, and
     * telling the client to retry would send it to crash against the same
     * wall.
     */
    AIRPORT_CATALOG_ERROR("Airport master integration broken"),

    /**
     * The database did not provide a connection in time or the query exceeded
     * its cap. It goes out as {@code 503} with {@code Retry-After}: it is
     * retryable and there was nothing wrong with the request.
     */
    DATABASE_UNAVAILABLE("Database unavailable"),

    UNSUPPORTED_REQUEST("Unsupported request"),
    INTERNAL_ERROR("Internal error");

    private static final String PROBLEM_BASE = "https://api.twa.example/problems/";

    private final String title;

    ApiErrorCode(String title) {
        this.title = title;
    }

    /** Human-readable summary of the problem type. */
    public String title() {
        return title;
    }

    /** URI that identifies the problem type. */
    public URI type() {
        return URI.create(PROBLEM_BASE + name().toLowerCase(Locale.ROOT).replace('_', '-'));
    }
}
