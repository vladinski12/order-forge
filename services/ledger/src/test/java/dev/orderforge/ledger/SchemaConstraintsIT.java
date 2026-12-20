package dev.orderforge.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.util.UUID;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

/**
 * Rules of the V1 schema (SPECS §5.2).
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "spring.flyway.enabled=true")
class SchemaConstraintsIT {

    private static final String CHECK_VIOLATION = "23514";
    private static final String UNIQUE_VIOLATION = "23505";
    private static final String FOREIGN_KEY_VIOLATION = "23503";

    @Autowired
    private TestDatabase database;

    private JdbcClient jdbc;
    private PlatformTransactionManager transactionManager;
    private TransactionStatus transaction;

    // As the owner, because the app may not add accounts or currencies.
    // Every test rolls back, so rows never leak between tests and commit-time triggers never fire.
    @BeforeEach
    void begin() {
        var session = database.connectAs(TestDatabase.OWNER);
        jdbc = session.jdbc();
        transactionManager = session.transactionManager();
        transaction = transactionManager.getTransaction(null);
    }

    @AfterEach
    void rollBack() {
        transactionManager.rollback(transaction);
    }

    @Test
    void acceptsValidRows() {
        UUID account = insertAccount(randomName(), "EUR");
        UUID transaction = insertTransaction("m".repeat(128), UUID.randomUUID(), "EUR");

        assertThatCode(() -> {
                    insertEntry(transaction, account, 1, "DEBIT");
                    insertEntry(transaction, account, 1, "CREDIT");
                })
                .doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(longs = {0, -1})
    void rejectsAmountThatIsNotPositive(long amount) {
        UUID account = insertAccount(randomName(), "EUR");
        UUID transaction = insertTransaction(randomName(), UUID.randomUUID(), "EUR");

        assertRejected(CHECK_VIOLATION, () -> insertEntry(transaction, account, amount, "DEBIT"));
    }

    @Test
    void rejectsUnknownEntryType() {
        UUID account = insertAccount(randomName(), "EUR");
        UUID transaction = insertTransaction(randomName(), UUID.randomUUID(), "EUR");

        assertRejected(CHECK_VIOLATION, () -> insertEntry(transaction, account, 1, "REFUND"));
    }

    // Only codes in `currencies` are allowed: well-formed but unseeded ones (USD, XYZ) too are rejected.
    @ParameterizedTest
    @ValueSource(strings = {"USD", "XYZ", "eur"})
    void rejectsAccountInUnknownCurrency(String currency) {
        assertRejected(FOREIGN_KEY_VIOLATION, () -> insertAccount(randomName(), currency));
    }

    @ParameterizedTest
    @ValueSource(strings = {"USD", "XYZ", "eur"})
    void rejectsTransactionInUnknownCurrency(String currency) {
        assertRejected(FOREIGN_KEY_VIOLATION, () -> insertTransaction(randomName(), UUID.randomUUID(), currency));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 129})
    void rejectsMessageIdOutsideOneTo128Characters(int length) {
        assertRejected(CHECK_VIOLATION, () -> insertTransaction("m".repeat(length), UUID.randomUUID(), "EUR"));
    }

    @Test
    void rejectsDuplicateMessageId() {
        String messageId = randomName();
        insertTransaction(messageId, UUID.randomUUID(), "EUR");

        assertRejected(UNIQUE_VIOLATION, () -> insertTransaction(messageId, UUID.randomUUID(), "EUR"));
    }

    @Test
    void rejectsDuplicateOrderId() {
        UUID orderId = UUID.randomUUID();
        insertTransaction(randomName(), orderId, "EUR");

        assertRejected(UNIQUE_VIOLATION, () -> insertTransaction(randomName(), orderId, "EUR"));
    }

    // One transaction per order (SPECS §5.3.4), whatever its currency.
    @Test
    void rejectsDuplicateOrderIdInAnotherCurrency() {
        UUID orderId = UUID.randomUUID();
        insertTransaction(randomName(), orderId, "EUR");
        jdbc.sql("INSERT INTO currencies (code) VALUES ('TST')").update();

        assertRejected(UNIQUE_VIOLATION, () -> insertTransaction(randomName(), orderId, "TST"));
    }

    @Test
    void rejectsDuplicateAccountNameInTheSameCurrency() {
        String name = randomName();
        insertAccount(name, "EUR");

        assertRejected(UNIQUE_VIOLATION, () -> insertAccount(name, "EUR"));
    }

    @Test
    void acceptsTheSameAccountNameInAnotherCurrency() {
        String name = randomName();
        insertAccount(name, "EUR");
        jdbc.sql("INSERT INTO currencies (code) VALUES ('TST')").update();

        assertThatCode(() -> insertAccount(name, "TST")).doesNotThrowAnyException();
    }

    // The V2 trigger on entries rejects it before the foreign key is checked.
    @Test
    void rejectsEntryForUnknownTransaction() {
        UUID account = insertAccount(randomName(), "EUR");

        assertRejected(CHECK_VIOLATION, () -> insertEntry(UUID.randomUUID(), account, 1, "DEBIT"));
    }

    @Test
    void rejectsEntryForUnknownAccount() {
        UUID transaction = insertTransaction(randomName(), UUID.randomUUID(), "EUR");

        assertRejected(FOREIGN_KEY_VIOLATION, () -> insertEntry(transaction, UUID.randomUUID(), 1, "DEBIT"));
    }

    private UUID insertAccount(String name, String currency) {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO accounts (id, name, currency) VALUES (?, ?, ?)")
                .params(id, name, currency)
                .update();
        return id;
    }

    private UUID insertTransaction(String messageId, UUID orderId, String currency) {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO transactions (id, message_id, order_id, currency) VALUES (?, ?, ?, ?)")
                .params(id, messageId, orderId, currency)
                .update();
        return id;
    }

    private void insertEntry(UUID transactionId, UUID accountId, long amount, String type) {
        jdbc.sql("INSERT INTO entries (id, transaction_id, account_id, amount, type) VALUES (?, ?, ?, ?, ?)")
                .params(UUID.randomUUID(), transactionId, accountId, amount, type)
                .update();
    }

    private static String randomName() {
        return UUID.randomUUID().toString();
    }

    private static void assertRejected(String sqlState, ThrowingCallable insert) {
        assertThatThrownBy(insert)
                .rootCause()
                .isInstanceOfSatisfying(
                        SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo(sqlState));
    }
}
