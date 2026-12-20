package dev.orderforge.ledger.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class BalancedTransactionTest {

    @Test
    void acceptsDebitsThatEqualCredits() {
        List<Entry> entries = List.of(entry(EntryType.DEBIT, 100, "EUR"), entry(EntryType.CREDIT, 100, "EUR"));

        assertThat(new BalancedTransaction(entries).entries()).isEqualTo(entries);
    }

    @Test
    void acceptsOneDebitSplitOverSeveralCredits() {
        List<Entry> entries = List.of(
                entry(EntryType.DEBIT, 100, "EUR"),
                entry(EntryType.CREDIT, 60, "EUR"),
                entry(EntryType.CREDIT, 40, "EUR"));

        assertThat(new BalancedTransaction(entries).entries()).isEqualTo(entries);
    }

    @Test
    void rejectsNoEntries() {
        assertThatThrownBy(() -> new BalancedTransaction(List.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("empty");
    }

    @Test
    void rejectsSingleSidedTransaction() {
        List<Entry> entries = List.of(entry(EntryType.DEBIT, 100, "EUR"));

        assertThatThrownBy(() -> new BalancedTransaction(entries))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not balanced");
    }

    @Test
    void rejectsDebitsThatDoNotEqualCredits() {
        List<Entry> entries = List.of(entry(EntryType.DEBIT, 100, "EUR"), entry(EntryType.CREDIT, 99, "EUR"));

        assertThatThrownBy(() -> new BalancedTransaction(entries))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not balanced");
    }

    @Test
    void rejectsMixedCurrencies() {
        List<Entry> entries = List.of(entry(EntryType.DEBIT, 100, "EUR"), entry(EntryType.CREDIT, 100, "USD"));

        assertThatThrownBy(() -> new BalancedTransaction(entries))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("same currency");
    }

    @Test
    void acceptsBalancedAmountsThatSumToMoreThanLong() {
        List<Entry> entries = List.of(
                entry(EntryType.DEBIT, Long.MAX_VALUE, "EUR"),
                entry(EntryType.DEBIT, Long.MAX_VALUE, "EUR"),
                entry(EntryType.CREDIT, Long.MAX_VALUE, "EUR"),
                entry(EntryType.CREDIT, Long.MAX_VALUE, "EUR"));

        assertThat(new BalancedTransaction(entries).entries()).isEqualTo(entries);
    }

    // As longs, these three debits wrap around to exactly 0 and look balanced.
    @Test
    void rejectsDebitsThatWouldWrapAroundToZero() {
        List<Entry> entries = List.of(
                entry(EntryType.DEBIT, Long.MAX_VALUE, "EUR"),
                entry(EntryType.DEBIT, Long.MAX_VALUE, "EUR"),
                entry(EntryType.DEBIT, 2, "EUR"));

        assertThatThrownBy(() -> new BalancedTransaction(entries))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not balanced");
    }

    @Test
    void ignoresChangesToTheOriginalList() {
        List<Entry> entries =
                new ArrayList<>(List.of(entry(EntryType.DEBIT, 100, "EUR"), entry(EntryType.CREDIT, 100, "EUR")));
        BalancedTransaction transaction = new BalancedTransaction(entries);

        entries.add(entry(EntryType.DEBIT, 1, "EUR"));

        assertThat(transaction.entries()).hasSize(2);
    }

    private static Entry entry(EntryType type, long amount, String currency) {
        return new Entry(UUID.randomUUID(), type, new Money(amount, currency));
    }
}
