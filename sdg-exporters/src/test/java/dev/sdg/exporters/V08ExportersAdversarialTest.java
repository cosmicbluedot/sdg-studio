package dev.sdg.exporters;

import dev.sdg.core.config.ChaosConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.QualityReport;
import dev.sdg.core.generator.SyntheticDataGenerator;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.schema.SchemaModel;
import org.junit.jupiter.api.Test;

import java.io.StringWriter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Adversarial probes for ChaosInjectorRowSink + SQL literal safety across all dialects
 * (including DB2 LUW / DB2 z/OS / GENERIC) and JdbcChaosGuard edge cases.
 */
class V08ExportersAdversarialTest {

    @Test
    void sqlScriptExporterHandlesBadDateFormatAcrossAllSevenDialects() throws Exception {
        String ddl = """
                CREATE TABLE audit_events (
                    id INT PRIMARY KEY,
                    event_date DATE NOT NULL,
                    event_time TIME NOT NULL,
                    created_at TIMESTAMP NOT NULL
                );
                """;
        for (DialectType dialect : DialectType.values()) {
            SchemaModel schema = new DdlSchemaParser().parse(ddl, dialect);
            ProjectConfig cfg = new ProjectConfig();
            cfg.setName("chaos-all-" + dialect.name().toLowerCase());
            cfg.setDialect(dialect);
            cfg.setSeed(2026L);
            cfg.setDefaultRows(25);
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
            assertThat(report.chaosManifest().totalInjections()).isGreaterThan(0L);
            String sql = buffers.get("seed.sql").toString();
            assertThat(sql).contains("'99/99/INVALID'");
        }
    }

    @Test
    void jdbcChaosGuardHandlesNanAndNegativeRatesSafely() {
        ChaosConfig nanChaos = new ChaosConfig();
        nanChaos.setEnabled(true);
        nanChaos.setRate(Double.NaN);
        assertThatCode(() -> JdbcChaosGuard.assertSafeForJdbc(nanChaos, true)).doesNotThrowAnyException();

        ChaosConfig negChaos = new ChaosConfig();
        negChaos.setEnabled(true);
        negChaos.setRate(-0.1);
        assertThatCode(() -> JdbcChaosGuard.assertSafeForJdbc(negChaos, true)).doesNotThrowAnyException();

        ChaosConfig tinyChaos = new ChaosConfig();
        tinyChaos.setEnabled(true);
        tinyChaos.setRate(1e-6);
        assertThatThrownBy(() -> JdbcChaosGuard.assertSafeForJdbc(tinyChaos, true))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
