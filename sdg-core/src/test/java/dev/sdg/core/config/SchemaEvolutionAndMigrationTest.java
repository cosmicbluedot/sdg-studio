package dev.sdg.core.config;

import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.schema.SchemaModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SchemaEvolutionAndMigrationTest {

    private final ProjectConfigLoader loader = new ProjectConfigLoader();
    private final ProjectConfigMigrator migrator = new ProjectConfigMigrator(loader);

    @Test
    void legacyYamlWithoutSchemaVersionLoadsAndNormalizesTo05() {
        ProjectConfig cfg = loader.parseYaml("""
                name: legacy-proj
                dialect: POSTGRESQL
                seed: 42
                """);

        assertThat(cfg.getSchemaVersion()).isNull();
        assertThat(cfg.effectiveSchemaVersion()).isEqualTo("0.5");
        assertThat(ProjectConfig.CURRENT_SCHEMA_VERSION).isEqualTo("0.8");
    }

    @Test
    void currentAndOlderSchemaVersionsLoadCleanly() {
        ProjectConfig v05 = loader.parseYaml("""
                schemaVersion: "0.5"
                name: v05-proj
                dialect: MYSQL
                """);
        assertThat(v05.getSchemaVersion()).isEqualTo("0.5");
        assertThat(v05.effectiveSchemaVersion()).isEqualTo("0.5");

        ProjectConfig v06 = loader.parseYaml("""
                schemaVersion: "0.6"
                name: v06-proj
                dialect: POSTGRESQL
                """);
        assertThat(v06.getSchemaVersion()).isEqualTo("0.6");
        assertThat(v06.effectiveSchemaVersion()).isEqualTo("0.6");

        ProjectConfig v08 = loader.parseYaml("""
                schemaVersion: "0.8"
                name: v08-proj
                dialect: POSTGRESQL
                """);
        assertThat(v08.getSchemaVersion()).isEqualTo("0.8");
        assertThat(v08.effectiveSchemaVersion()).isEqualTo("0.8");
    }

    @Test
    void newerOrInvalidSchemaVersionFailsFastOnLoadAndValidateDetailed(@TempDir Path tempDir) throws Exception {
        for (String newer : List.of("0.9", "0.10", "1.0", "2.1")) {
            String yaml = "schemaVersion: \"" + newer + "\"\nname: future-proj\ndialect: POSTGRESQL\n";
            assertThatThrownBy(() -> loader.parseYaml(yaml))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(newer)
                    .hasMessageContaining("upgrade SDG Studio");

            Path path = tempDir.resolve("future-" + newer + ".yaml");
            Files.writeString(path, yaml, StandardCharsets.UTF_8);
            assertThatThrownBy(() -> loader.load(path))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("upgrade SDG Studio");
        }

        assertThatThrownBy(() -> loader.parseYaml("schemaVersion: \"not-a-semver\"\nname: bad\n"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid schemaVersion");

        assertThatThrownBy(() -> ProjectConfigLoader.compareSchemaVersions("9999999999999.0", "0.6"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("out of range");

        assertThatThrownBy(() -> ProjectConfigLoader.compareSchemaVersions("", "0.6"))
                .isInstanceOf(IllegalArgumentException.class);

        // validateDetailed reports ERROR for programmatically configured newer or invalid schemaVersion
        SchemaModel emptySchema = new SchemaModel(DialectType.POSTGRESQL, List.of());

        ProjectConfig newerCfg = new ProjectConfig();
        newerCfg.setSchemaVersion("0.9");
        List<ValidationIssue> newerIssues = loader.validateDetailed(emptySchema, newerCfg);
        assertThat(newerIssues)
                .anySatisfy(i -> {
                    assertThat(i.severity()).isEqualTo(ValidationIssue.Severity.ERROR);
                    assertThat(i.code()).isEqualTo("UNSUPPORTED_SCHEMA_VERSION");
                    assertThat(i.message()).contains("upgrade SDG Studio");
                });

        ProjectConfig badCfg = new ProjectConfig();
        badCfg.setSchemaVersion("bad-ver");
        List<ValidationIssue> badIssues = loader.validateDetailed(emptySchema, badCfg);
        assertThat(badIssues)
                .anySatisfy(i -> {
                    assertThat(i.severity()).isEqualTo(ValidationIssue.Severity.ERROR);
                    assertThat(i.code()).isEqualTo("INVALID_SCHEMA_VERSION");
                });

        // Blank schemaVersion normalizes to null and produces no schemaVersion validation error
        ProjectConfig blankCfg = new ProjectConfig();
        blankCfg.setSchemaVersion("   ");
        assertThat(blankCfg.getSchemaVersion()).isNull();
        assertThat(loader.validateDetailed(emptySchema, blankCfg)).isEmpty();
    }

    @Test
    void migratorPreservesHeaderAndInlineCommentsWhenUpgradingLegacyYaml() {
        String raw = """
                # yaml-language-server: $schema=../../sdg-project.schema.json
                # Enterprise billing workspace
                ---
                # Top-level config

                name: billing-demo # keep inline comment
                dialect: POSTGRESQL
                seed: 42
                tables:
                  # Customer table rules
                  customers:
                    rows: 100 # enough for CI
                """;

        ProjectConfigMigrator.MigrationResult result = migrator.migrate(raw);

        assertThat(result.fromVersion()).isEqualTo("0.5");
        assertThat(result.toVersion()).isEqualTo("0.8");
        assertThat(result.changed()).isTrue();
        assertThat(result.notes()).isNotEmpty();
        assertThat(result.updatedYaml()).isEqualTo("""
                # yaml-language-server: $schema=../../sdg-project.schema.json
                # Enterprise billing workspace
                ---
                # Top-level config

                schemaVersion: "0.8"
                name: billing-demo # keep inline comment
                dialect: POSTGRESQL
                seed: 42
                tables:
                  # Customer table rules
                  customers:
                    rows: 100 # enough for CI
                """);

        // Second migration is an idempotent no-op
        ProjectConfigMigrator.MigrationResult second = migrator.migrate(result.updatedYaml());
        assertThat(second.changed()).isFalse();
        assertThat(second.fromVersion()).isEqualTo("0.8");
        assertThat(second.toVersion()).isEqualTo("0.8");
        assertThat(second.updatedYaml()).isEqualTo(result.updatedYaml());
    }

    @Test
    void migratorUpdatesExistingSchemaVersionLineInPlaceAndPreservesCrlfAndInlineComment() {
        String raw = "# Header\r\nschemaVersion: '0.5' # pinned for v0.5\r\nname: win-proj\r\ndialect: SQL_SERVER\r\n";

        ProjectConfigMigrator.MigrationResult result = migrator.migrate(raw);

        assertThat(result.changed()).isTrue();
        assertThat(result.fromVersion()).isEqualTo("0.5");
        assertThat(result.toVersion()).isEqualTo("0.8");
        assertThat(result.updatedYaml())
                .isEqualTo("# Header\r\nschemaVersion: \"0.8\" # pinned for v0.5\r\nname: win-proj\r\ndialect: SQL_SERVER\r\n");
    }

    @Test
    void migratorSupportsDryRunAndWriteOnFilesAndRejectsBlankOrFuture(@TempDir Path tempDir) throws Exception {
        Path yamlPath = tempDir.resolve("sdg-project.yaml");
        String original = "name: disk-proj\ndialect: POSTGRESQL\n";
        Files.writeString(yamlPath, original, StandardCharsets.UTF_8);

        // Dry run does not modify file
        ProjectConfigMigrator.MigrationResult dry = migrator.migrateFile(yamlPath, false);
        assertThat(dry.changed()).isTrue();
        assertThat(Files.readString(yamlPath, StandardCharsets.UTF_8)).isEqualTo(original);

        // Write mode updates file
        ProjectConfigMigrator.MigrationResult written = migrator.migrateFile(yamlPath, true);
        assertThat(written.changed()).isTrue();
        assertThat(Files.readString(yamlPath, StandardCharsets.UTF_8))
                .startsWith("schemaVersion: \"0.8\"\nname: disk-proj\n");

        // Rejects blank, missing file, and future schemaVersion
        assertThatThrownBy(() -> migrator.migrate("   ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> migrator.migrateFile(tempDir.resolve("missing.yaml"), false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> migrator.migrate("schemaVersion: \"1.0\"\nname: future\n"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("upgrade SDG Studio");
    }
}
