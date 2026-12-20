package dev.orderforge.ledger.domain;

import java.math.BigInteger;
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
        // BigInteger, because a sum of longs can overflow.
        BigInteger totalMinorUnits =
                entries.stream().map(BalancedTransaction::signedMinorUnits).reduce(BigInteger.ZERO, BigInteger::add);
        if (totalMinorUnits.signum() != 0) {
            throw new IllegalArgumentException("Transaction is not balanced: total minor units = " + totalMinorUnits);
        }
    }

    private static BigInteger signedMinorUnits(Entry entry) {
        BigInteger minorUnits = BigInteger.valueOf(entry.amount().minorUnits());
        return entry.type() == EntryType.DEBIT ? minorUnits : minorUnits.negate();
    }
}
