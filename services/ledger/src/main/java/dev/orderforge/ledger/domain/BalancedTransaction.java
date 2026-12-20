package dev.orderforge.ledger.domain;

import java.util.List;

public record BalancedTransaction(List<Entry> entries) {

    public BalancedTransaction {
        entries = List.copyOf(entries);
        validate(entries);
    }

    private static void validate(List<Entry> entries) {
        if (entries.isEmpty()) {
            throw new IllegalArgumentException("Entries cannot be empty");
        }
        String currency = entries.getFirst().amount().currency();
        if (!entries.stream().allMatch(entry -> entry.amount().currency().equals(currency))) {
            throw new IllegalArgumentException("All entries must have the same currency");
        }
        long totalMinorUnits = entries.stream()
                .mapToLong(entry -> entry.type() == EntryType.DEBIT
                        ? entry.amount().minorUnits()
                        : -entry.amount().minorUnits())
                .reduce(0, Math::addExact);
        if (totalMinorUnits != 0) {
            throw new IllegalArgumentException("Transaction is not balanced: total minor units = " + totalMinorUnits);
        }
    }
}
