package dev.orderforge.ledger;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

@TestConfiguration(proxyBeanMethods = false)
class TestcontainersConfiguration {

    @Bean
    PostgreSQLContainer postgresContainer() {
        // postgres:18 (18.7), pinned so tests always run the same image.
        return new PostgreSQLContainer(DockerImageName.parse(
                        "postgres@sha256:64c8b0d31e4ab6ea665e8426ea406a94bf52de3c05b3a4a8bf713704eefa9328"))
                .withDatabaseName("ledger")
                .withUsername(TestDatabase.SUPERUSER)
                .withPassword(TestDatabase.PASSWORD)
                .withEnv("LEDGER_OWNER_PASSWORD", TestDatabase.PASSWORD)
                .withEnv("LEDGER_APP_PASSWORD", TestDatabase.PASSWORD)
                .withEnv("LEDGER_READONLY_PASSWORD", TestDatabase.PASSWORD)
                // The same script compose.yaml uses, so the tests prove the real setup.
                .withCopyFileToContainer(
                        MountableFile.forHostPath("db/init-roles.sh", 0755),
                        "/docker-entrypoint-initdb.d/init-roles.sh");
    }

    // Not @ServiceConnection: it would connect both the app and Flyway as the superuser. The app
    // keeps the user from application.yaml; only Flyway runs as the owner.
    @Bean
    DynamicPropertyRegistrar databaseProperties(PostgreSQLContainer postgres) {
        return registry -> {
            registry.add("spring.datasource.url", postgres::getJdbcUrl);
            registry.add("spring.datasource.password", () -> TestDatabase.PASSWORD);
            registry.add("spring.flyway.url", postgres::getJdbcUrl);
            registry.add("spring.flyway.user", () -> TestDatabase.OWNER);
            registry.add("spring.flyway.password", () -> TestDatabase.PASSWORD);
        };
    }

    @Bean
    TestDatabase testDatabase(PostgreSQLContainer postgres) {
        return new TestDatabase(postgres);
    }
}
