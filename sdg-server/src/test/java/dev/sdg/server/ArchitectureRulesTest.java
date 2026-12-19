package dev.sdg.server;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.sql.DriverManager;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Enforces clean module layering and security guardrails across {@code dev.sdg..}.
 */
class ArchitectureRulesTest {

    private static JavaClasses classes;

    @BeforeAll
    static void importClasses() {
        classes = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("dev.sdg.core", "dev.sdg.server");
    }

    @Test
    void coreEngineNeverDependsOnServerOrExporters() {
        noClasses()
                .that().resideInAPackage("dev.sdg.core..")
                .should().dependOnClassesThat().resideInAnyPackage("dev.sdg.server..", "dev.sdg.exporters..")
                .check(classes);
    }

    @Test
    void restControllersNeverBypassServiceLayerToCallDriverManagerDirectly() {
        noClasses()
                .that().areAnnotatedWith(RestController.class)
                .should().dependOnClassesThat().areAssignableTo(DriverManager.class)
                .check(classes);
    }

    @Test
    void everyRestControllerMountsUnderApiPrefix() {
        classes()
                .that().resideInAPackage("dev.sdg.server..")
                .and().areAnnotatedWith(RestController.class)
                .should().beAnnotatedWith(RequestMapping.class)
                .check(classes);

        classes.stream()
                .filter(c -> c.isAnnotatedWith(RestController.class))
                .forEach(c -> {
                    RequestMapping rm = c.getAnnotationOfType(RequestMapping.class);
                    String[] paths = rm.value().length > 0 ? rm.value() : rm.path();
                    assertThat(paths)
                            .as("Controller %s must declare a /api* @RequestMapping", c.getSimpleName())
                            .isNotEmpty()
                            .allSatisfy(p -> assertThat(p).startsWith("/api"));
                });
    }

    @Test
    void onlyServerMainEntrypointMayInvokeSystemExit() {
        noClasses()
                .that().resideInAPackage("dev.sdg.server..")
                .and().doNotHaveFullyQualifiedName(SdgServerApplication.class.getName())
                .should().callMethod(System.class, "exit", int.class)
                .check(classes);
    }
}
