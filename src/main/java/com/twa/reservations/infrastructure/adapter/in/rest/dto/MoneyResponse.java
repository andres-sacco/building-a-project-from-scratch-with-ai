package com.twa.reservations.infrastructure.adapter.in.rest.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Amount with its currency.
 *
 * <p>The amount goes out as a string and not as a JSON number so that the
 * client receives it with the exact precision it was stored with: a JavaScript
 * {@code double} cannot represent {@code 1350.10}.
 *
 * @param amount   amount as an exact decimal, with two decimals
 * @param currency ISO 4217 code
 */
@Schema(name = "Money", description = "Amount with its currency. An amount is never sent without a currency.")
public record MoneyResponse(
        @Schema(description = "Amount as an exact decimal, with two decimals.", example = "1350.00")
        String amount,

        @Schema(description = "ISO 4217 currency code.", example = "USD")
        String currency) {}
