package dev.sdg.exporters.parquet;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.SyntheticDataGenerator;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.schema.SchemaModel;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericRecord;
import org.apache.parquet.avro.AvroParquetReader;
import org.apache.parquet.conf.PlainParquetConfiguration;
import org.apache.parquet.hadoop.ParquetReader;
import org.apache.parquet.io.LocalInputFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ParquetExporterTest {

    @Test
    void writesAndReadsParquetPureJava25Nio(@TempDir Path tempDir) throws Exception {
        SchemaModel schema = new DdlSchemaParser().parse("""
                CREATE TABLE core.customer (
                    id INT PRIMARY KEY,
                    code CHAR(9) NOT NULL,
                    balance DECIMAL(10, 2) NOT NULL,
                    active BOOLEAN NOT NULL
                );
                """, DialectType.POSTGRESQL);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setDefaultRows(50);

        try (ParquetExporter exporter = new ParquetExporter(tempDir)) {
            new SyntheticDataGenerator().generate(schema, cfg, exporter);
        }

        Path parquetFile = tempDir.resolve("core.customer.parquet");
        assertThat(parquetFile).exists();

        List<GenericRecord> records = new ArrayList<>();
        try (ParquetReader<GenericRecord> reader = AvroParquetReader.<GenericRecord>builder(
                        new LocalInputFile(parquetFile), new PlainParquetConfiguration())
                .withDataModel(GenericData.get())
                .build()) {
            GenericRecord rec;
            while ((rec = reader.read()) != null) {
                records.add(rec);
            }
        }
        assertThat(records).hasSize(50);
        assertThat(records.getFirst().get("id")).isInstanceOf(Integer.class);
        assertThat(records.getFirst().get("code")).isNotNull();
    }
}
