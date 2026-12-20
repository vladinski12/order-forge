package dev.orderforge.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.util.UUID;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Balance rules of the V2 triggers and the V3 accounts (SPECS §5.3). The balance check runs at
 * commit, so these tests really commit; random ids keep them independent. They run as ledger_app
 * unless a test says otherwise, so they also prove its grants are enough.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "spring.flyway.enabled=true")
class BalanceTriggersIT {

    private static final String CHECK_VIOLATION = "23514";

    @Autowired
    private JdbcClient appJdbc;

    @Autowired
    private PlatformTransactionManager appTransactionManager;

    @Autowired
    private TestDatabase database;

    private JdbcClient jdbc;
    private TransactionTemplate dbTransaction;
    private UUID clearing;
    private UUID revenue;

    @BeforeEach
    void setUp() {
        jdbc = appJdbc;
        dbTransaction = new TransactionTemplate(appTransactionManager);
        clearing = seededAccount("payments-clearing");
        revenue = seededAccount("sales-revenue");
    }

    @Test
    void acceptsBalancedTransaction() {
        UUID transaction = commitBalancedTransaction();

        assertThat(entryCount(transaction)).isEqualTo(2);
    }

    // Two maximum amounts add up to more than a BIGINT; the check must compare them, not overflow.
    @Test
    void acceptsDebitsThatSumToMoreThanBigint() {
        assertThatCode(() -> dbTransaction.executeWithoutResult(status -> {
                    UUID transaction = insertTransaction();
                    for (int i = 0; i < 2; i++) {
                        insertEntry(transaction, clearing, Long.MAX_VALUE, "DEBIT");
                        insertEntry(transaction, revenue, Long.MAX_VALUE, "CREDIT");
                    }
                }))
                .doesNotThrowAnyException();
    }

    @Test
    void rejectsUnbalancedTransactionAtCommit() {
        assertRejectedAtCommit("is unbalanced: debits 100, credits 99", () -> {
            UUID transaction = insertTransaction();
            insertEntry(transaction, clearing, 100, "DEBIT");
            insertEntry(transaction, revenue, 99, "CREDIT");
        });
    }

    @Test
    void rejectsSingleSidedTransactionAtCommit() {
        assertRejectedAtCommit("is unbalanced: debits 100, credits 0", () -> {
            UUID transaction = insertTransaction();
            insertEntry(transaction, clearing, 100, "DEBIT");
        });
    }

    @Test
    void rejectsTransactionWithoutEntriesAtCommit() {
        assertRejectedAtCommit("has no entries", this::insertTransaction);
    }

    @Test
    void rejectsEntriesOnAccountsInAnotherCurrencyAtCommit() {
        switchTo(TestDatabase.OWNER); // only the owner can add a currency and an account
        assertRejectedAtCommit("another currency", () -> {
            jdbc.sql("INSERT INTO currencies (code) VALUES ('TST')").update();
            UUID foreignAccount = UUID.randomUUID();
            jdbc.sql("INSERT INTO accounts (id, name, currency) VALUES (?, 'sales-revenue', 'TST')")
                    .params(foreignAccount)
                    .update();
            UUID transaction = insertTransaction();
            insertEntry(transaction, clearing, 100, "DEBIT");
            insertEntry(transaction, foreignAccount, 100, "CREDIT");
        });
    }

    // Forcing the check early must not let later entries through unchecked.
    @Test
    void rejectsUnbalancedEntryAddedAfterTheCheckWasForcedEarly() {
        dbTransaction.executeWithoutResult(status -> {
            UUID transaction = insertBalancedTransaction();
            jdbc.sql("SET CONSTRAINTS ALL IMMEDIATE").update();

            assertRejected("is unbalanced", () -> insertEntry(transaction, clearing, 1, "DEBIT"));
            status.setRollbackOnly();
        });
    }

    // Rejected by the insert itself, before any balance check runs.
    @Test
    void rejectsEntryForTransactionInsertedByAnotherDbTransaction() {
        UUID transaction = commitBalancedTransaction();

        dbTransaction.executeWithoutResult(status -> {
            assertRejected(
                    "was not inserted by the current DB transaction",
                    () -> insertEntry(transaction, clearing, 1, "DEBIT"));
            status.setRollbackOnly();
        });
    }

    // Balanced, so the balance check alone would accept it and the order's amount would double.
    @Test
    void rejectsBalancedPairAddedToCommittedTransaction() {
        UUID transaction = commitBalancedTransaction();

        assertRejected(
                "was not inserted by the current DB transaction",
                () -> jdbc.sql("""
                        INSERT INTO entries (id, transaction_id, account_id, amount, type)
                        VALUES (gen_random_uuid(), :transaction, :clearing, 100, 'DEBIT'),
                               (gen_random_uuid(), :transaction, :revenue, 100, 'CREDIT')
                        """)
                        .param("transaction", transaction)
                        .param("clearing", clearing)
                        .param("revenue", revenue)
                        .update());
        assertThat(entryCount(transaction)).isEqualTo(2);
    }

    @Test
    void acceptsEntriesWhenTheTransactionWasInsertedInsideSavepoint() {
        assertThatCode(() -> dbTransaction.executeWithoutResult(status -> {
                    Object savepoint = status.createSavepoint();
                    UUID transaction = insertTransaction();
                    status.releaseSavepoint(savepoint);
                    insertEntry(transaction, clearing, 100, "DEBIT");
                    insertEntry(transaction, revenue, 100, "CREDIT");
                }))
                .doesNotThrowAnyException();
    }

    @Test
    void ignoresCreationIdAndTimeSentByTheClient() {
        dbTransaction.executeWithoutResult(status -> {
            UUID transaction = insertTransactionCreatedAs("1", "2020-01-01T00:00:00Z");

            assertThat(jdbc.sql("""
                                    SELECT created_xact = pg_current_xact_id() AND created_at = now()
                                    FROM transactions WHERE id = ?
                                    """).param(transaction).query(Boolean.class).single())
                    .isTrue();
            status.setRollbackOnly();
        });
    }

    // A restore into a new cluster keeps the old ids while the counter starts again, so an old row
    // can end up with the current id. Its creation time still gives it away.
    @Test
    void rejectsEntryForRestoredTransactionWhoseIdCameUpAgain() {
        switchTo(TestDatabase.SUPERUSER); // only a superuser can skip triggers
        dbTransaction.executeWithoutResult(status -> {
            String currentXact = jdbc.sql("SELECT pg_current_xact_id()::text")
                    .query(String.class)
                    .single();
            // Like a restore, this inserts the row without firing triggers.
            jdbc.sql("SET LOCAL session_replication_role = replica").update();
            UUID transaction = insertTransactionCreatedAs(currentXact, "2020-01-01T00:00:00Z");
            jdbc.sql("SET LOCAL session_replication_role = origin").update();

            assertRejected(
                    "was not inserted by the current DB transaction",
                    () -> insertEntry(transaction, clearing, 1, "DEBIT"));
            status.setRollbackOnly();
        });
    }

    // Postgres looks in temporary tables first by default, so a fake "entries" could fool the check.
    @Test
    void temporaryTableCannotHideUnbalancedEntries() {
        switchTo(TestDatabase.SUPERUSER); // the ledger's own users can't create temporary tables
        assertRejectedAtCommit("is unbalanced", () -> {
            UUID transaction = insertTransaction();
            insertEntry(transaction, clearing, 100, "DEBIT");
            jdbc.sql("CREATE TEMPORARY TABLE entries ON COMMIT DROP AS SELECT * FROM public.entries")
                    .update();
            jdbc.sql("""
                            INSERT INTO pg_temp.entries (id, transaction_id, account_id, amount, type)
                            VALUES (gen_random_uuid(), ?, ?, 100, 'CREDIT')
                            """).params(transaction, revenue).update();
        });
    }

    // The same trick against the late-entry check: a fake parent row that looks freshly inserted.
    @Test
    void temporaryTableCannotFakeTheParentOfLateEntry() {
        switchTo(TestDatabase.SUPERUSER);
        UUID transaction = commitBalancedTransaction();

        dbTransaction.executeWithoutResult(status -> {
            jdbc.sql("""
                            CREATE TEMPORARY TABLE transactions ON COMMIT DROP AS
                            SELECT id, pg_current_xact_id() AS created_xact, now() AS created_at
                            FROM public.transactions
                            """).update();

            assertRejected(
                    "was not inserted by the current DB transaction",
                    () -> insertEntry(transaction, clearing, 1, "DEBIT"));
            status.setRollbackOnly();
        });
    }

    private void switchTo(String user) {
        var session = database.connectAs(user);
        jdbc = session.jdbc();
        dbTransaction = new TransactionTemplate(session.transactionManager());
    }

    private UUID commitBalancedTransaction() {
        return dbTransaction.execute(status -> insertBalancedTransaction());
    }

    private UUID insertBalancedTransaction() {
        UUID transaction = insertTransaction();
        insertEntry(transaction, clearing, 100, "DEBIT");
        insertEntry(transaction, revenue, 100, "CREDIT");
        return transaction;
    }

    private UUID insertTransaction() {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO transactions (id, message_id, order_id, currency) VALUES (?, ?, ?, 'EUR')")
                .params(id, UUID.randomUUID().toString(), UUID.randomUUID())
                .update();
        return id;
    }

    private UUID insertTransactionCreatedAs(String createdXact, String createdAt) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO transactions (id, message_id, order_id, currency, created_xact, created_at)
                        VALUES (?, ?, ?, 'EUR', ?::xid8, ?::timestamptz)
                        """)
                .params(id, UUID.randomUUID().toString(), UUID.randomUUID(), createdXact, createdAt)
                .update();
        return id;
    }

    private void insertEntry(UUID transactionId, UUID accountId, long amount, String type) {
        jdbc.sql("INSERT INTO entries (id, transaction_id, account_id, amount, type) VALUES (?, ?, ?, ?, ?)")
                .params(UUID.randomUUID(), transactionId, accountId, amount, type)
                .update();
    }

    private UUID seededAccount(String name) {
        return jdbc.sql("SELECT id FROM accounts WHERE name = ? AND currency = 'EUR'")
                .param(name)
                .query(UUID.class)
                .single();
    }

    private long entryCount(UUID transactionId) {
        return jdbc.sql("SELECT count(*) FROM entries WHERE transaction_id = ?")
                .param(transactionId)
                .query(Long.class)
                .single();
    }

    /** The statements themselves must succeed; only the commit may fail. */
    private void assertRejectedAtCommit(String reason, Runnable statements) {
        assertRejected(
                reason,
                () -> dbTransaction.executeWithoutResult(
                        status -> assertThatCode(statements::run).doesNotThrowAnyException()));
    }

    private static void assertRejected(String reason, ThrowingCallable action) {
        assertThatThrownBy(action).rootCause().isInstanceOfSatisfying(SQLException.class, e -> {
            assertThat(e.getSQLState()).isEqualTo(CHECK_VIOLATION);
            assertThat(e.getMessage()).contains(reason);
        });
    }
}
