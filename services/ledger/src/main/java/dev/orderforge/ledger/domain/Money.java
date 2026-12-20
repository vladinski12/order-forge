package dev.orderforge.ledger.domain;

public record Money(long minorUnits, String currency) {

    public Money {
        if (minorUnits <= 0) {
            throw new IllegalArgumentException("Money amount must be positive: " + minorUnits);
        }
        if (currency == null || !currency.matches("[A-Z]{3}")) {
            // Leaves the value out: it comes from a message and would end up in logs and DLQ headers.
            throw new IllegalArgumentException("Currency must be three uppercase letters");
        }
    }
}
