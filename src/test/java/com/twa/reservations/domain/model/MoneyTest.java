package com.twa.reservations.domain.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.twa.reservations.domain.exception.InvalidMoneyException;
import java.math.BigDecimal;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@DisplayName("Money")
class MoneyTest {

    @Test
    @DisplayName("accepts an amount with two decimals")
    void acceptsValidAmount() {
        Money money = Money.of("1250.50", "USD");

        assertThat(money.amount()).isEqualByComparingTo("1250.50");
        assertThat(money.currency()).isEqualTo("USD");
    }

    @Test
    @DisplayName("normalizes the scale so that value equality works")
    void normalizesScale() {
        assertThat(Money.of("100.0", "USD")).isEqualTo(Money.of("100.00", "USD"));
        assertThat(Money.of("100", "USD")).isEqualTo(Money.of("100.00", "USD"));
    }

    @Test
    @DisplayName("normalizes the currency to uppercase")
    void normalizesCurrency() {
        assertThat(Money.of("10.00", " usd ").currency()).isEqualTo("USD");
    }

    @Test
    @DisplayName("accepts a zero amount")
    void acceptsZero() {
        assertThat(Money.of("0", "ARS").amount()).isEqualByComparingTo("0.00");
    }

    @Test
    @DisplayName("rejects negative amounts")
    void rejectsNegativeAmount() {
        assertThatThrownBy(() -> Money.of("-0.01", "USD"))
                .isInstanceOf(InvalidMoneyException.class)
                .hasMessageContaining("cannot be negative");
    }

    @Test
    @DisplayName("rejects more than two decimals, which the NUMERIC(10,2) column cannot store")
    void rejectsTooManyDecimals() {
        assertThatThrownBy(() -> Money.of("10.001", "USD"))
                .isInstanceOf(InvalidMoneyException.class)
                .hasMessageContaining("decimals");
    }

    @Test
    @DisplayName("rejects amounts that exceed the column precision")
    void rejectsAmountOverColumnPrecision() {
        assertThatThrownBy(() -> Money.of("100000000.00", "USD"))
                .isInstanceOf(InvalidMoneyException.class)
                .hasMessageContaining("exceeds the maximum");
    }

    @ParameterizedTest
    @ValueSource(strings = {"US", "USDD", "US1", "$$$"})
    @DisplayName("rejects currencies that are not ISO 4217")
    void rejectsInvalidCurrency(String currency) {
        assertThatThrownBy(() -> Money.of("10.00", currency))
                .isInstanceOf(InvalidMoneyException.class)
                .hasMessageContaining("ISO 4217");
    }

    @Test
    @DisplayName("requires amount and currency")
    void rejectsMissingValues() {
        assertThatThrownBy(() -> new Money(null, "USD"))
                .isInstanceOf(InvalidMoneyException.class)
                .hasMessageContaining("amount is required");
        assertThatThrownBy(() -> new Money(BigDecimal.TEN, null))
                .isInstanceOf(InvalidMoneyException.class)
                .hasMessageContaining("currency is required");
    }
}
