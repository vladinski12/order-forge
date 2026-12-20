package dev.orderforge.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

/**
 * Guards the shipped application.yaml. Every IT turns Flyway on for its own database, so without
 * this test nothing would notice the app being switched to migrate at startup (SPECS §5.3).
 */
class ApplicationConfigTest {

    @Test
    void appNeverRunsMigrations() throws Exception {
        assertThat(property("spring.flyway.enabled")).isEqualTo(false);
    }

    @Test
    void serviceAlwaysConnectsAsLedgerApp() throws Exception {
        assertThat(property("spring.datasource.username")).isEqualTo("ledger_app");
    }

    @Test
    void onlyHealthEndpointIsExposed() throws Exception {
        assertThat(property("management.endpoints.web.exposure.include")).isEqualTo("health");
    }

    private static Object property(String name) throws Exception {
        List<PropertySource<?>> sources =
                new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yaml"));
        return sources.getFirst().getProperty(name);
    }
}
