package com.twa.reservations.infrastructure.adapter.out.airport.catalog;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * City as the catalog API returns it in a 200.
 *
 * <p>Only the two fields the contract declares in the successful response are
 * mapped ({@code BaseDTO}: {@code name} and {@code code}). Everything else the
 * API may send ({@code timeZone}, {@code country}) is ignored on purpose:
 * bringing in fields nobody uses turns any addition by the provider into a
 * change on our side.
 *
 * <p>That is exactly what {@code ignoreUnknown} is for: the provider adding a
 * field must not break reservations.
 *
 * <p>It is an adapter DTO, not a domain model: it does not cross the port.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CatalogCity(String code, String name) {}
