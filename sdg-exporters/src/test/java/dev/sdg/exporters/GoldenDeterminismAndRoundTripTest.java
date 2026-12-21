package dev.sdg.exporters;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.generator.ExistingKeyProvider;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.QualityReport;
import dev.sdg.core.generator.SeedFileLoader;
import dev.sdg.core.generator.SyntheticDataGenerator;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.StringWriter;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class GoldenDeterminismAndRoundTripTest {

    private static final long GOLDEN_SEED = 2026L;

    @Test
    void ecommercePostgresProducesIdenticalSha256DigestsAndZeroViolations() throws Exception {
        assertExampleDeterministicAndValid("ecommerce-postgres", false);
    }

    @Test
    void enterpriseInvariantsProducesIdenticalSha256DigestsAndZeroViolations() throws Exception {
        assertExampleDeterministicAndValid("enterprise-invariants", true);
    }

    @Test
    void csvExportAndFastCsvSeedLoaderRoundTripLosslesslyAcrossTypesAndSpecialStrings(@TempDir Path tempDir)
            throws Exception {
        TableId tableId = TableId.of("app", "roundtrip_items");
        TableDef table = new TableDef(
                tableId,
                List.of(
                        ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("big_id", LogicalType.BIGINT).nullable(true).build(),
                        ColumnDef.builder("amount", LogicalType.DECIMAL).precision(12).scale(2).nullable(true).build(),
                        ColumnDef.builder("ratio", LogicalType.DOUBLE).nullable(true).build(),
                        ColumnDef.builder("active", LogicalType.BOOLEAN).nullable(true).build(),
                        ColumnDef.builder("order_date", LogicalType.DATE).nullable(true).build(),
                        ColumnDef.builder("created_at", LogicalType.TIMESTAMP).nullable(true).build(),
                        ColumnDef.builder("note", LogicalType.STRING).nullable(true).build()
                ),
                List.of("id"), List.of(), List.of(), List.of()
        );

        Map<String, Object> row0 = new LinkedHashMap<>();
        row0.put("id", 1);
        row0.put("big_id", 9_876_543_210L);
        row0.put("amount", new BigDecimal("1234.56"));
        row0.put("ratio", 3.14159d);
        row0.put("active", Boolean.TRUE);
        row0.put("order_date", LocalDate.of(2026, 6, 15));
        row0.put("created_at", LocalDateTime.of(2026, 6, 15, 14, 30, 45));
        row0.put("note", "  leading and trailing spaces  ");

        Map<String, Object> row1 = new LinkedHashMap<>();
        row1.put("id", 2);
        row1.put("big_id", -42L);
        row1.put("amount", new BigDecimal("0.05"));
        row1.put("ratio", -0.25d);
        row1.put("active", Boolean.FALSE);
        row1.put("order_date", LocalDate.of(2025, 12, 31));
        row1.put("created_at", LocalDateTime.of(2025, 12, 31, 23, 59, 59));
        row1.put("note", "comma, \"quoted\", slash\\path\nline2\n🚀 日本語");

        Map<String, Object> row2 = new LinkedHashMap<>();
        row2.put("id", 3);
        row2.put("big_id", null);
        row2.put("amount", null);
        row2.put("ratio", null);
        row2.put("active", null);
        row2.put("order_date", null);
        row2.put("created_at", null);
        row2.put("note", null);

        Map<String, Object> row3 = new LinkedHashMap<>();
        row3.put("id", 4);
        row3.put("big_id", 0L);
        row3.put("amount", new BigDecimal("-99.90"));
        row3.put("ratio", 0.0d);
        row3.put("active", Boolean.TRUE);
        row3.put("order_date", LocalDate.of(2026, 1, 1));
        row3.put("created_at", LocalDateTime.of(2026, 1, 1, 0, 0, 0));
        row3.put("note", "   ");

        List<Map<String, Object>> expectedRows = List.of(row0, row1, row2, row3);

        try (CsvExporter csv = new CsvExporter(tempDir)) {
            csv.onTableStart(table, TableMode.GENERATE);
            for (int i = 0; i < expectedRows.size(); i++) {
                csv.onRow(new GeneratedRow(tableId, i, expectedRows.get(i), null));
            }
            csv.onTableEnd(table, expectedRows.size());
        }

        Path csvFile = tempDir.resolve("app.roundtrip_items.csv");
        assertThat(csvFile).exists();

        List<Map<String, Object>> loadedRows = SeedFileLoader.loadCsv(csvFile, table);
        assertThat(loadedRows).isEqualTo(expectedRows);
    }

    private static void assertExampleDeterministicAndValid(String exampleName, boolean expectAssertions)
            throws Exception {
        Path wsDir = resolveExampleDir(exampleName);
        ProjectConfigLoader configLoader = new ProjectConfigLoader();
        ProjectConfig config = configLoader.load(wsDir.resolve("sdg-project.yaml"));
        config.setSeed(GOLDEN_SEED);
        if (config.getReferenceDate() == null || config.getReferenceDate().isBlank()) {
            config.setReferenceDate("2026-06-15");
        }

        List<Path> ddlPaths = config.getDdlFiles().stream().map(wsDir::resolve).toList();
        SchemaModel schema = new DdlSchemaParser().parseFiles(ddlPaths, config.getDialect());

        RunArtifacts run1 = runInMemory(schema, config, wsDir);
        RunArtifacts run2 = runInMemory(schema, config, wsDir);

        assertThat(run1.report().totalRowsGenerated()).isGreaterThan(0L);
        assertThat(run1.report().allForeignKeysVerified()).isTrue();
        assertThat(run1.report().allAssertionsPassed()).isTrue();
        assertThat(run1.report().assertions())
                .allSatisfy(ar -> assertThat(ar.passed()).as("Assertion %s failed: %s", ar.name(), ar.details()).isTrue());
        if (expectAssertions) {
            assertThat(run1.report().assertions()).isNotEmpty();
        }

        assertThat(run2.report().allForeignKeysVerified()).isTrue();
        assertThat(run2.report().allAssertionsPassed()).isTrue();

        assertThat(run1.sqlDigests()).isNotEmpty().isEqualTo(run2.sqlDigests());
        assertThat(run1.csvDigests()).isNotEmpty().isEqualTo(run2.csvDigests());
    }

    private static RunArtifacts runInMemory(SchemaModel schema, ProjectConfig config, Path wsDir) throws Exception {
        Map<String, StringWriter> sqlBuffers = new LinkedHashMap<>();
        Map<String, StringWriter> csvBuffers = new LinkedHashMap<>();
        QualityReport report;
        try (CompositeRowSink sink = new CompositeRowSink(List.of(
                SqlScriptExporter.inMemory(config.getDialect(), Map.of(), config.getChunkCommitSize(), sqlBuffers),
                CsvExporter.inMemory(csvBuffers)
        ))) {
            report = new SyntheticDataGenerator().generate(schema, config, sink, wsDir, ExistingKeyProvider.EMPTY);
        }
        return new RunArtifacts(report, sha256All(sqlBuffers), sha256All(csvBuffers));
    }

    private static Map<String, String> sha256All(Map<String, StringWriter> buffers) throws Exception {
        Map<String, String> digests = new LinkedHashMap<>();
        for (Map.Entry<String, StringWriter> entry : buffers.entrySet()) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(entry.getValue().toString().getBytes(StandardCharsets.UTF_8));
            digests.put(entry.getKey(), HexFormat.of().formatHex(hash));
        }
        return digests;
    }

    private static Path resolveExampleDir(String exampleName) {
        Path parentRelative = Path.of("..", "examples", exampleName);
        if (Files.isDirectory(parentRelative)) {
            return parentRelative;
        }
        return Path.of("examples", exampleName);
    }

    private record RunArtifacts(
            QualityReport report,
            Map<String, String> sqlDigests,
            Map<String, String> csvDigests
    ) {}
}
