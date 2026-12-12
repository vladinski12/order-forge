package dev.orderforge.ledger;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

@Import(TestcontainersConfiguration.class)
// The app never migrates on its own (application.yaml); tests turn it on for their throwaway database.
@SpringBootTest(properties = "spring.flyway.enabled=true")
class LedgerApplicationIT {

    @Test
    void contextLoads() {}
}
