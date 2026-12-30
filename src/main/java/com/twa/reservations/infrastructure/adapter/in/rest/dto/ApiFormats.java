package com.twa.reservations.infrastructure.adapter.in.rest.dto;

/**
 * Regular expressions of the contract, in a single place.
 *
 * <p>They are here and not repeated in each DTO so that they match the
 * OpenAPI {@code pattern}s: if one is changed, it is changed only once and the
 * contract and the validation do not diverge.
 */
public final class ApiFormats {

    /** IATA airport code, in uppercase. */
    public static final String AIRPORT_CODE = "^[A-Z]{3}$";

    /** ISO 4217 currency code, in uppercase. */
    public static final String CURRENCY_CODE = "^[A-Z]{3}$";

    /**
     * Decimal amount with up to two decimal places.
     *
     * <p>Eight integer digits: it is the maximum the data model
     * ({@code NUMERIC(10,2)}) and the {@code Money} value object accept.
     * Rejecting it here returns a 400 with the field flagged, instead of a
     * database error.
     */
    public static final String DECIMAL_AMOUNT = "^\\d{1,8}(\\.\\d{1,2})?$";

    /** Sort criterion accepted by the listing: {@code field,direction}. */
    public static final String SORT = "^(createdAt|firstDepartureAt),(asc|desc)$";

    private ApiFormats() {}
}
