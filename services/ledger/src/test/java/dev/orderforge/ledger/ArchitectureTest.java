package dev.orderforge.ledger;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

/** Keeps the money rules apart from Spring, database and messaging code. */
class ArchitectureTest {

    private static final JavaClasses PRODUCTION_CODE = new ClassFileImporter()
            .withImportOption(new ImportOption.DoNotIncludeTests())
            .importPackages("dev.orderforge.ledger");

    // An allowlist, not "no Spring": it also catches java.sql and any library added later.
    @Test
    void domainDependsOnlyOnPlainJava() {
        classes()
                .that()
                .resideInAPackage("dev.orderforge.ledger.domain..")
                .should()
                .onlyDependOnClassesThat()
                .resideInAnyPackage(
                        "dev.orderforge.ledger.domain..", "java.lang..", "java.math..", "java.time..", "java.util..")
                .check(PRODUCTION_CODE);
    }
}
