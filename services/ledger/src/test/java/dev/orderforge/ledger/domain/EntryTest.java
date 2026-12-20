package dev.orderforge.ledger.domain;

import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import java.util.UUID;
import org.junit.jupiter.api.Test;

class EntryTest {

    private static final UUID ACCOUNT = UUID.randomUUID();
    private static final Money AMOUNT = new Money(100, "EUR");

    @Test
    void rejectsMissingAccount() {
        assertThatNullPointerException()
                .isThrownBy(() -> new Entry(null, EntryType.DEBIT, AMOUNT))
                .withMessage("accountId");
    }

    // The balance check counts everything that isn't a DEBIT as a credit, so null must not get in.
    @Test
    void rejectsMissingType() {
        assertThatNullPointerException()
                .isThrownBy(() -> new Entry(ACCOUNT, null, AMOUNT))
                .withMessage("type");
    }

    @Test
    void rejectsMissingAmount() {
        assertThatNullPointerException()
                .isThrownBy(() -> new Entry(ACCOUNT, EntryType.DEBIT, null))
                .withMessage("amount");
    }
}
