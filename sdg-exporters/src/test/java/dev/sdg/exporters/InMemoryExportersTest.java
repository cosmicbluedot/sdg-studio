package dev.sdg.exporters;

import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import org.junit.jupiter.api.Test;

import java.io.StringWriter;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class InMemoryExportersTest {

    @Test
    void sqlAndCsvInMemoryExportersFormatWithoutTouchingDisk() throws Exception {
        SchemaModel schema = new DdlSchemaParser().parse(
                "CREATE TABLE users (id INT PRIMARY KEY, email VARCHAR(120));",
                DialectType.POSTGRESQL
        );
        TableDef users = schema.allTables().getFirst();
        GeneratedRow row = new GeneratedRow(users.id(), 0, Map.of("id", 1, "email", "ada@example.com"), null);

        Map<String, StringWriter> sqlBufs = new LinkedHashMap<>();
        try (SqlScriptExporter sql = SqlScriptExporter.inMemory(DialectType.POSTGRESQL, Map.of(), 100, sqlBufs)) {
            sql.onTableStart(users, TableMode.GENERATE);
            sql.onRow(row);
            sql.onTableEnd(users, 1);
        }
        assertThat(sqlBufs).containsKey("seed.sql");
        assertThat(sqlBufs.get("seed.sql").toString())
                .contains("INSERT INTO")
                .contains("ada@example.com");

        Map<String, StringWriter> csvBufs = new LinkedHashMap<>();
        try (CsvExporter csv = CsvExporter.inMemory(csvBufs)) {
            csv.onTableStart(users, TableMode.GENERATE);
            csv.onRow(row);
            csv.onTableEnd(users, 1);
        }
        assertThat(csvBufs).hasSize(1);
        String csvText = csvBufs.values().iterator().next().toString();
        assertThat(csvText).contains("id,email").contains("1,ada@example.com");
    }
}
