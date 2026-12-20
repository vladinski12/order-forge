package dev.orderforge.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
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
 * The V4 triggers stop even ledger_owner, who has every privilege on the tables (SPECS §5.3).
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "spring.flyway.enabled=true")
class AppendOnlyIT {

    private static final String CHECK_VIOLATION = "23514";

    @Autowired
    private TestDatabase database;

    private JdbcClient owner;
    private PlatformTransactionManager transactionManager;
    private TransactionStatus transaction;

    // Every test rolls back, so if a trigger is missing the change doesn't reach the other tests.
    @BeforeEach
    void begin() {
        var session = database.connectAs(TestDatabase.OWNER);
        owner = session.jdbc();
        transactionManager = session.transactionManager();
        transaction = transactionManager.getTransaction(null);
    }

    @AfterEach
    void rollBack() {
        transactionManager.rollback(transaction);
    }

    // TRUNCATE needs CASCADE here: without it, the foreign keys reject it before the trigger runs.
    @ParameterizedTest
    @ValueSource(
            strings = {
                "UPDATE currencies SET code = code",
                "DELETE FROM currencies",
                "TRUNCATE currencies CASCADE",
                "UPDATE transactions SET order_id = order_id",
                "DELETE FROM transactions",
                "TRUNCATE transactions CASCADE",
                "UPDATE entries SET amount = amount",
                "DELETE FROM entries",
                "TRUNCATE entries",
                "DELETE FROM accounts",
                "TRUNCATE accounts CASCADE",
            })
    void ownerCannotChangeLedgerData(String sql) {
        assertBlocked(sql);
    }

    @Test
    void ownerCannotMoveAccountToAnotherCurrency() {
        owner.sql("INSERT INTO currencies (code) VALUES ('TST')").update();

        assertBlocked("UPDATE accounts SET currency = 'TST' WHERE name = 'sales-revenue'");
    }

    @Test
    void ownerCanRenameAccount() {
        assertThat(owner.sql("UPDATE accounts SET name = 'renamed' WHERE name = 'sales-revenue'")
                        .update())
                .isEqualTo(1);
    }

    private void assertBlocked(String sql) {
        assertThatThrownBy(() -> owner.sql(sql).update()).rootCause().isInstanceOfSatisfying(SQLException.class, e -> {
            assertThat(e.getSQLState()).isEqualTo(CHECK_VIOLATION);
            assertThat(e.getMessage()).contains("ledger data never changes");
        });
    }
}
