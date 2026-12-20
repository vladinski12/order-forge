package dev.orderforge.ledger;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Connects to the test Postgres as any of its users; the app itself is always ledger_app. */
record TestDatabase(PostgreSQLContainer container) {

    static final String SUPERUSER = "postgres";
    static final String OWNER = "ledger_owner";
    static final String APP = "ledger_app";
    static final String READONLY = "ledger_readonly";
    /** Every user of the throwaway database has the same password. */
    static final String PASSWORD = "test";

    record Session(JdbcClient jdbc, PlatformTransactionManager transactionManager) {}

    Session connectAs(String user) {
        var dataSource = new DriverManagerDataSource(container.getJdbcUrl(), user, PASSWORD);
        return new Session(JdbcClient.create(dataSource), new JdbcTransactionManager(dataSource));
    }
}
