package dev.orderforge.ledger.domain;

import java.util.Objects;
import java.util.UUID;

public record Entry(UUID accountId, EntryType type, Money amount) {

    public Entry {
        Objects.requireNonNull(accountId, "accountId");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(amount, "amount");
    }
}
