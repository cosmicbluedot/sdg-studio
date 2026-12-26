package dev.sdg.exporters.parquet;

import dev.sdg.core.config.ChaosConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.QualityReport;
import dev.sdg.core.generator.SyntheticDataGenerator;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;
import org.apache.parquet.avro.AvroParquetReader;
import org.apache.parquet.conf.PlainParquetConfiguration;
import org.apache.parquet.hadoop.ParquetFileReader;
import org.apache.parquet.hadoop.ParquetReader;
import org.apache.parquet.hadoop.metadata.CompressionCodecName;
import org.apache.parquet.io.LocalInputFile;
import org.apache.parquet.schema.LogicalTypeAnnotation;
import org.apache.parquet.schema.MessageType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ParquetChaosResilienceTest {

    @Test
    void badDateFormatDowngradesTemporalColumnsToStringSoMalformedStringsSurvive(@TempDir Path tempDir)
            throws Exception {
        SchemaModel schema = new DdlSchemaParser().parse("""
                CREATE TABLE telemetry (
                    id INT PRIMARY KEY,
                    event_date DATE NOT NULL,
                    event_time TIME NOT NULL,
                    created_at TIMESTAMP NOT NULL
                );
                """, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setName("parquet-chaos-bad-date");
        cfg.setDialect(DialectType.POSTGRESQL);
        cfg.setSeed(2026L);
        cfg.setDefaultRows(40);
        ChaosConfig chaos = new ChaosConfig();
        chaos.setEnabled(true);
        chaos.setRate(0.5);
        chaos.setModes(List.of(ChaosConfig.ChaosMode.BAD_DATE_FORMAT));
        cfg.setChaos(chaos);

        QualityReport report;
        try (ParquetExporter exporter = new ParquetExporter(
                tempDir,
                CompressionCodecName.UNCOMPRESSED,
                ParquetExporter.ParquetTypeMode.NATIVE_LOGICAL,
                chaos)) {
            report = new SyntheticDataGenerator().generate(schema, cfg, exporter);
        }

        assertThat(report.chaosManifest()).isNotNull();
        assertThat(report.chaosManifest().totalInjections()).isGreaterThan(0);

        Path parquetFile = tempDir.resolve("public.telemetry.parquet");
        assertThat(parquetFile).exists();

        try (ParquetFileReader fileReader = ParquetFileReader.open(
                new LocalInputFile(parquetFile),
                org.apache.parquet.ParquetReadOptions.builder(new PlainParquetConfiguration())
                        .withCodecFactory(PureJavaCodecFactory.INSTANCE)
                        .build())) {
            MessageType pqSchema = fileReader.getFooter().getFileMetaData().getSchema();
            assertThat(pqSchema.getType("event_date").asPrimitiveType().getLogicalTypeAnnotation())
                    .isEqualTo(LogicalTypeAnnotation.stringType());
            assertThat(pqSchema.getType("event_time").asPrimitiveType().getLogicalTypeAnnotation())
                    .isEqualTo(LogicalTypeAnnotation.stringType());
            assertThat(pqSchema.getType("created_at").asPrimitiveType().getLogicalTypeAnnotation())
                    .isEqualTo(LogicalTypeAnnotation.stringType());
        }

        List<String> allValues = new ArrayList<>();
        try (ParquetReader<GenericRecord> reader = AvroParquetReader.<GenericRecord>builder(
                        new LocalInputFile(parquetFile), new PlainParquetConfiguration())
                .withDataModel(GenericData.get())
                .build()) {
            GenericRecord rec;
            while ((rec = reader.read()) != null) {
                allValues.add(String.valueOf(rec.get("event_date")));
                allValues.add(String.valueOf(rec.get("event_time")));
                allValues.add(String.valueOf(rec.get("created_at")));
            }
        }
        assertThat(allValues).contains("99/99/INVALID");
    }

    @Test
    void nativeLogicalHandlesMalformedDateAndOverflowDecimalWithoutChaosConfig(@TempDir Path tempDir)
            throws Exception {
        TableId tableId = TableId.of("public", "fallback_chaos");
        List<ColumnDef> cols = List.of(
                ColumnDef.builder("d_date", LogicalType.DATE).nullable(true).build(),
                ColumnDef.builder("t_time", LogicalType.TIME).nullable(true).build(),
                ColumnDef.builder("ts_ts", LogicalType.TIMESTAMP).nullable(true).build(),
                ColumnDef.builder("dec_small", LogicalType.DECIMAL).precision(8).scale(2).nullable(true).build(),
                ColumnDef.builder("dec_med", LogicalType.DECIMAL).precision(14).scale(2).nullable(true).build()
        );
        TableDef table = new TableDef(tableId, cols, List.of(), List.of(), List.of(), List.of());

        Map<String, Object> badRow = new LinkedHashMap<>();
        badRow.put("d_date", "99/99/INVALID");
        badRow.put("t_time", "99/99/INVALID");
        badRow.put("ts_ts", "99/99/INVALID");
        badRow.put("dec_small", new BigDecimal("999999999.99")); // exceeds INT32 decimal(8,2)
        badRow.put("dec_med", new BigDecimal("9999999999999999999.99")); // exceeds INT64 decimal(14,2)

        Map<String, Object> goodRow = new LinkedHashMap<>();
        goodRow.put("d_date", LocalDate.of(2026, 5, 1));
        goodRow.put("t_time", "12:00:00");
        goodRow.put("ts_ts", "2026-05-01T12:00:00");
        goodRow.put("dec_small", new BigDecimal("12.34"));
        goodRow.put("dec_med", new BigDecimal("56.78"));

        try (ParquetExporter exporter = new ParquetExporter(
                tempDir, CompressionCodecName.UNCOMPRESSED, ParquetExporter.ParquetTypeMode.NATIVE_LOGICAL)) {
            exporter.onTableStart(table, TableMode.GENERATE);
            exporter.onRow(new GeneratedRow(tableId, 0, badRow, null));
            exporter.onRow(new GeneratedRow(tableId, 1, goodRow, null));
            exporter.onTableEnd(table, 2);
        }

        Path parquetFile = tempDir.resolve("public.fallback_chaos.parquet");
        assertThat(parquetFile).exists();
        try (ParquetFileReader reader = ParquetFileReader.open(
                new LocalInputFile(parquetFile),
                org.apache.parquet.ParquetReadOptions.builder(new PlainParquetConfiguration()).build())) {
            assertThat(reader.getRecordCount()).isEqualTo(2L);
        }
    }

    @Test
    void badDateChaosPredicateCoversDisabledModesAndTargetTables() {
        TableDef table = new TableDef(
                TableId.of("ds1", "public", "orders"),
                List.of(ColumnDef.builder("id", LogicalType.INTEGER).build()),
                List.of("id"), List.of(), List.of(), List.of());

        assertThat(ParquetExporter.isBadDateChaosActive(null, table)).isFalse();

        ChaosConfig disabled = new ChaosConfig();
        disabled.setEnabled(false);
        disabled.setRate(0.1);
        assertThat(ParquetExporter.isBadDateChaosActive(disabled, table)).isFalse();

        ChaosConfig zeroRate = new ChaosConfig();
        zeroRate.setEnabled(true);
        zeroRate.setRate(0.0);
        assertThat(ParquetExporter.isBadDateChaosActive(zeroRate, table)).isFalse();

        ChaosConfig otherMode = new ChaosConfig();
        otherMode.setEnabled(true);
        otherMode.setRate(0.1);
        otherMode.setModes(List.of(ChaosConfig.ChaosMode.FK_ORPHAN));
        assertThat(ParquetExporter.isBadDateChaosActive(otherMode, table)).isFalse();

        ChaosConfig emptyModesAllTables = new ChaosConfig();
        emptyModesAllTables.setEnabled(true);
        emptyModesAllTables.setRate(0.1);
        assertThat(ParquetExporter.isBadDateChaosActive(emptyModesAllTables, null)).isTrue();

        emptyModesAllTables.setTargetTables(List.of("other_table"));
        assertThat(ParquetExporter.isBadDateChaosActive(emptyModesAllTables, table)).isFalse();

        emptyModesAllTables.setTargetTables(List.of("orders"));
        assertThat(ParquetExporter.isBadDateChaosActive(emptyModesAllTables, table)).isTrue();

        emptyModesAllTables.setTargetTables(List.of("public.orders"));
        assertThat(ParquetExporter.isBadDateChaosActive(emptyModesAllTables, table)).isTrue();

        emptyModesAllTables.setTargetTables(List.of("ds1::public.orders"));
        assertThat(ParquetExporter.isBadDateChaosActive(emptyModesAllTables, table)).isTrue();
    }
}
