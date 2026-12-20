package dev.orderforge.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/** What each database user may and may not do (SPECS §5.3, "Roles and grants"). */
@Import(TestcontainersConfiguration.class)
@SpringBootTest(properties = "spring.flyway.enabled=true")
class PermissionsIT {

    private static final String INSUFFICIENT_PRIVILEGE = "42501";

    /** The app's own connection. */
    @Autowired
    private JdbcClient app;

    @Autowired
    private TestDatabase database;

    @Test
    void serviceConnectsAsLedgerApp() {
        assertThat(query(app, "SELECT current_user::text")).containsExactly("ledger_app");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "UPDATE currencies SET code = code",
                "DELETE FROM currencies",
                "TRUNCATE currencies CASCADE",
                "INSERT INTO currencies (code) VALUES ('TST')",
                "UPDATE accounts SET name = name",
                "DELETE FROM accounts",
                "TRUNCATE accounts CASCADE",
                "INSERT INTO accounts (id, name, currency) VALUES (gen_random_uuid(), 'x', 'EUR')",
                "UPDATE transactions SET order_id = order_id",
                "DELETE FROM transactions",
                "TRUNCATE transactions CASCADE",
                "UPDATE entries SET amount = amount",
                "DELETE FROM entries",
                "TRUNCATE entries",
            })
    void appCannotChangeLedgerData(String sql) {
        assertDenied(app, sql);
    }

    // Each of these would let a compromised service get around the triggers.
    @ParameterizedTest
    @ValueSource(
            strings = {
                "SET session_replication_role = replica",
                "SET ROLE ledger_owner",
                "CREATE TABLE public.extra (id INT)",
                "CREATE TEMPORARY TABLE entries (id INT)",
            })
    void appCannotGetAroundTheTriggers(String sql) {
        assertDenied(app, sql);
    }

    // The complete list, so any extra grant fails here even if no other test tries to use it.
    // Grantee 0 is PUBLIC, which includes ledger_app.
    @Test
    void appHasExactlyTheseGrants() {
        assertThat(query(app, """
                        SELECT c.relname || ' ' || acl.privilege_type
                        FROM pg_class AS c CROSS JOIN LATERAL aclexplode(c.relacl) AS acl
                        WHERE c.relnamespace = 'public'::regnamespace
                            AND acl.grantee IN (0, 'ledger_app'::regrole)
                        """))
                .containsExactlyInAnyOrder(
                        "currencies SELECT",
                        "accounts SELECT",
                        "transactions SELECT",
                        "transactions INSERT",
                        "entries SELECT",
                        "entries INSERT");
    }

    @Test
    void idleTransactionsOfTheAppTimeOut() {
        assertThat(query(app, "SHOW idle_in_transaction_session_timeout")).containsExactly("30s");
    }

    @Test
    void noLedgerUserHasSpecialPowers() {
        assertThat(query(app, """
                        SELECT rolname::text FROM pg_roles
                        WHERE rolname LIKE 'ledger\\_%'
                            AND (rolsuper OR rolcreaterole OR rolcreatedb OR rolreplication OR rolbypassrls)
                        """)).isEmpty();
        assertThat(query(
                        app,
                        "SELECT member::regrole::text FROM pg_auth_members WHERE member::regrole::text LIKE 'ledger%'"))
                .isEmpty();
    }

    // An owner can drop the triggers, so neither the app nor the debugging user may own anything.
    @Test
    void onlyLedgerOwnerOwnsTheSchemaAndItsTables() {
        assertThat(query(app, """
                        SELECT DISTINCT relowner::regrole::text FROM pg_class
                        WHERE relnamespace = 'public'::regnamespace
                        UNION
                        SELECT nspowner::regrole::text FROM pg_namespace WHERE nspname = 'public'
                        """)).containsExactly("ledger_owner");
    }

    @Test
    void readonlyCanReadEveryTable() {
        JdbcClient readonly = database.connectAs(TestDatabase.READONLY).jdbc();

        assertThat(query(readonly, """
                        SELECT relname::text FROM pg_class
                        WHERE relnamespace = 'public'::regnamespace AND relkind = 'r'
                            AND NOT has_table_privilege(oid, 'SELECT')
                        """)).isEmpty();
        assertThat(query(readonly, "SELECT name FROM accounts")).contains("payments-clearing", "sales-revenue");
    }

    @Test
    void readonlyCanReadTablesAddedLater() {
        var owner = database.connectAs(TestDatabase.OWNER);

        new TransactionTemplate(owner.transactionManager()).executeWithoutResult(status -> {
            owner.jdbc().sql("CREATE TABLE added_later (id INT)").update();

            assertThat(query(owner.jdbc(), """
                            SELECT r FROM unnest(ARRAY['ledger_app', 'ledger_readonly']) AS r
                            WHERE has_table_privilege(r, 'added_later', 'SELECT')
                            """)).containsExactly("ledger_readonly");
            status.setRollbackOnly();
        });
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "INSERT INTO currencies (code) VALUES ('TST')",
                "INSERT INTO accounts (id, name, currency) VALUES (gen_random_uuid(), 'x', 'EUR')",
                "INSERT INTO transactions (id) VALUES (gen_random_uuid())",
                "INSERT INTO entries (id) VALUES (gen_random_uuid())",
                "UPDATE accounts SET name = name",
                "DELETE FROM entries",
                "TRUNCATE entries",
                "CREATE TEMPORARY TABLE entries (id INT)",
            })
    void readonlyCannotWrite(String sql) {
        assertDenied(database.connectAs(TestDatabase.READONLY).jdbc(), sql);
    }

    private static List<String> query(JdbcClient user, String sql) {
        return user.sql(sql).query(String.class).list();
    }

    private static void assertDenied(JdbcClient user, String sql) {
        assertThatThrownBy(() -> user.sql(sql).update())
                .rootCause()
                .isInstanceOfSatisfying(
                        SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo(INSUFFICIENT_PRIVILEGE));
    }
}
