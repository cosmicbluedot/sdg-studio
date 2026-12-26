package dev.sdg.exporters;

import dev.sdg.core.config.ChaosConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.QualityReport;
import dev.sdg.core.generator.SyntheticDataGenerator;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.schema.SchemaModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.StringWriter;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ChaosExportersAndGuardTest {

    @Test
    void jdbcChaosGuardBlocksUnlessDisabledOrExplicitlyAllowed() {
        assertThatCode(() -> JdbcChaosGuard.assertSafeForJdbc(null, true)).doesNotThrowAnyException();

        ChaosConfig disabled = new ChaosConfig();
        disabled.setEnabled(false);
        disabled.setRate(0.2);
        assertThatCode(() -> JdbcChaosGuard.assertSafeForJdbc(disabled, true)).doesNotThrowAnyException();

        ChaosConfig zeroRate = new ChaosConfig();
        zeroRate.setEnabled(true);
        zeroRate.setRate(0.0);
        assertThatCode(() -> JdbcChaosGuard.assertSafeForJdbc(zeroRate, true)).doesNotThrowAnyException();

        ChaosConfig active = new ChaosConfig();
        active.setEnabled(true);
        active.setRate(0.15);
        active.setAllowConstraintViolations(false);

        assertThatCode(() -> JdbcChaosGuard.assertSafeForJdbc(active, false)).doesNotThrowAnyException();
        assertThatThrownBy(() -> JdbcChaosGuard.assertSafeForJdbc(active, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("allowConstraintViolations");

        active.setAllowConstraintViolations(true);
        assertThatCode(() -> JdbcChaosGuard.assertSafeForJdbc(active, true)).doesNotThrowAnyException();
    }

    @Test
    void sqlScriptExporterEmitsQuotedLiteralForBadDateFormatAcrossDialects(@TempDir Path tempDir) throws Exception {
        String ddl = """
                CREATE TABLE events (
                    id INT PRIMARY KEY,
                    event_date DATE NOT NULL,
                    created_at TIMESTAMP NOT NULL
                );
                """;
        for (DialectType dialect : List.of(
                DialectType.POSTGRESQL, DialectType.MYSQL, DialectType.SQL_SERVER, DialectType.ORACLE)) {
            SchemaModel schema = new DdlSchemaParser().parse(ddl, dialect);
            ProjectConfig cfg = new ProjectConfig();
            cfg.setName("chaos-sql-" + dialect.name().toLowerCase());
            cfg.setDialect(dialect);
            cfg.setSeed(2026L);
            cfg.setDefaultRows(30);
            ChaosConfig chaos = new ChaosConfig();
            chaos.setEnabled(true);
            chaos.setRate(0.5);
            chaos.setModes(List.of(ChaosConfig.ChaosMode.BAD_DATE_FORMAT));
            cfg.setChaos(chaos);

            Map<String, StringWriter> buffers = new LinkedHashMap<>();
            QualityReport report;
            try (SqlScriptExporter exporter = SqlScriptExporter.inMemory(dialect, Map.of(), 100, buffers)) {
                report = new SyntheticDataGenerator().generate(schema, cfg, exporter);
            }

            assertThat(report.chaosManifest()).isNotNull();
            assertThat(report.chaosManifest().totalInjections()).isGreaterThan(0);
            assertThat(report.chaosManifest().countsByMode()).containsKey("BAD_DATE_FORMAT");
            String sql = buffers.get("seed.sql").toString();
            assertThat(sql).contains("'99/99/INVALID'");
        }
    }
}
