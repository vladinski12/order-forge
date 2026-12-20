package dev.orderforge.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class MoneyTest {

    @Test
    void shouldCreateMoneyWithValidAmountAndCurrency() {
        Money money = new Money(100, "USD");

        assertThat(money.minorUnits()).isEqualTo(100);
        assertThat(money.currency()).isEqualTo("USD");
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1})
    void rejectsAmountThatIsNotPositive(long amount) {
        assertThatThrownBy(() -> new Money(amount, "EUR")).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "eur", "EU", "EURO", "EU1"})
    void shouldThrowExceptionForInvalidCurrency(String currency) {
        assertThatThrownBy(() -> new Money(100, currency)).isInstanceOf(IllegalArgumentException.class);
    }
}
