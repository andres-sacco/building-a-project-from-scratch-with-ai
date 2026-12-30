package com.twa.reservations.domain.model;

import com.twa.reservations.domain.exception.InvalidMoneyException;
import java.math.BigDecimal;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Amount with its currency.
 *
 * <p>{@link BigDecimal} is used instead of {@code double}: amounts cannot
 * tolerate the representation error of binary floating point.
 *
 * <p>The limits mirror the {@code NUMERIC(10,2)} column of the data model, so
 * that an amount that cannot be persisted is rejected here and does not blow
 * up only at {@code INSERT} time.
 *
 * <p>The scale is normalized to two decimals in the constructor, so the
 * record's value equality works as expected: {@code 100.0 USD} and
 * {@code 100.00 USD} are the same amount, even though {@code BigDecimal.equals}
 * considers them different.
 */
public record Money(BigDecimal amount, String currency) {

    /** ISO 4217: three letters. */
    private static final Pattern CURRENCY = Pattern.compile("^[A-Z]{3}$");

    private static final int MAX_SCALE = 2;
    private static final BigDecimal MAX_AMOUNT = new BigDecimal("99999999.99");

    public Money {
        if (amount == null) {
            throw new InvalidMoneyException("The amount is required");
        }
        if (currency == null || currency.isBlank()) {
            throw new InvalidMoneyException("The currency is required");
        }
        currency = currency.trim().toUpperCase(Locale.ROOT);
        if (!CURRENCY.matcher(currency).matches()) {
            throw new InvalidMoneyException(
                    "The currency '%s' is not a valid ISO 4217 code (3 letters)".formatted(currency));
        }
        if (amount.signum() < 0) {
            throw new InvalidMoneyException("The amount cannot be negative: %s".formatted(amount));
        }
        if (amount.scale() > MAX_SCALE) {
            throw new InvalidMoneyException("The amount %s has more than %d decimals".formatted(amount, MAX_SCALE));
        }
        if (amount.compareTo(MAX_AMOUNT) > 0) {
            throw new InvalidMoneyException(
                    "The amount %s exceeds the maximum allowed (%s)".formatted(amount, MAX_AMOUNT));
        }
        amount = amount.setScale(MAX_SCALE, java.math.RoundingMode.UNNECESSARY);
    }

    public static Money of(String amount, String currency) {
        return new Money(new BigDecimal(amount), currency);
    }

    @Override
    public String toString() {
        return "%s %s".formatted(amount.toPlainString(), currency);
    }
}
