package dev.sdg.core.generator;

import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class SeedFileLoaderTest {

    @Test
    void preservesWhitespaceMultilineFieldsQuotesBackslashesEmojiAndNulls(@TempDir Path tempDir) throws Exception {
        TableDef table = sampleTable();
        Path csv = tempDir.resolve("rich-seed.csv");
        String content = """
                id , big_id , amount , ratio , active , order_date , created_at , note , extra_unmapped
                " 1 "," 9876543210 "," 12.50 "," 3.25 "," 1 "," 2026-06-15 "," 2026-06-15T09:30:00 ","  leading and trailing  ","  raw extra  "
                2,42,0.01,-1.5,false,2025-12-31,2025-12-31T23:59:59,"line1
                line2, ""quoted"", path\\to\\file, 🚀 日本語",raw2

                3,NULL,,NULL,true,NULL,,NULL,
                4,0,100.00,0.0,0,2026-01-01,2026-01-01T00:00:00,"   ",plain
                """;
        Files.writeString(csv, content, StandardCharsets.UTF_8);

        List<Map<String, Object>> rows = SeedFileLoader.loadCsv(csv, table);
        assertThat(rows).hasSize(4);

        Map<String, Object> r0 = rows.get(0);
        assertThat(r0.get("id")).isEqualTo(1);
        assertThat(r0.get("big_id")).isEqualTo(9876543210L);
        assertThat(r0.get("amount")).isEqualTo(new BigDecimal("12.50"));
        assertThat(r0.get("ratio")).isEqualTo(3.25d);
        assertThat(r0.get("active")).isEqualTo(Boolean.TRUE);
        assertThat(r0.get("order_date")).isEqualTo(LocalDate.of(2026, 6, 15));
        assertThat(r0.get("created_at")).isEqualTo(LocalDateTime.of(2026, 6, 15, 9, 30, 0));
        assertThat(r0.get("note")).isEqualTo("  leading and trailing  ");
        assertThat(r0.get("extra_unmapped")).isEqualTo("  raw extra  ");

        Map<String, Object> r1 = rows.get(1);
        assertThat(r1.get("id")).isEqualTo(2);
        assertThat(r1.get("active")).isEqualTo(Boolean.FALSE);
        assertThat(r1.get("note")).isEqualTo("line1\nline2, \"quoted\", path\\to\\file, 🚀 日本語");

        Map<String, Object> r2 = rows.get(2);
        assertThat(r2.get("id")).isEqualTo(3);
        assertThat(r2.get("big_id")).isNull();
        assertThat(r2.get("amount")).isNull();
        assertThat(r2.get("ratio")).isNull();
        assertThat(r2.get("active")).isEqualTo(Boolean.TRUE);
        assertThat(r2.get("order_date")).isNull();
        assertThat(r2.get("created_at")).isNull();
        assertThat(r2.get("note")).isNull();

        // Whitespace-only string must NOT be trimmed or coerced to null
        Map<String, Object> r3 = rows.get(3);
        assertThat(r3.get("active")).isEqualTo(Boolean.FALSE);
        assertThat(r3.get("note")).isEqualTo("   ");
    }

    @Test
    void stripsUtf8BomFromFirstHeaderInLoadCsvAndLoadRawCsv(@TempDir Path tempDir) throws Exception {
        TableDef table = new TableDef(
                TableId.of("app", "bom_test"),
                List.of(
                        ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("label", LogicalType.STRING).nullable(true).build()
                ),
                List.of("id"), List.of(), List.of(), List.of()
        );

        Path bomCsv = tempDir.resolve("bom.csv");
        Files.writeString(bomCsv, "\uFEFFid, label \n10,\"  hello 🌍\\world  \"\n", StandardCharsets.UTF_8);

        List<Map<String, Object>> coerced = SeedFileLoader.loadCsv(bomCsv, table);
        assertThat(coerced).hasSize(1);
        assertThat(coerced.getFirst()).containsEntry("id", 10);
        assertThat(coerced.getFirst()).containsEntry("label", "  hello 🌍\\world  ");

        List<Map<String, String>> raw = SeedFileLoader.loadRawCsv(bomCsv);
        assertThat(raw).hasSize(1);
        assertThat(raw.getFirst()).containsEntry("id", "10");
        assertThat(raw.getFirst()).containsEntry("label", "  hello 🌍\\world  ");
    }

    @Test
    void streamsRowsIncrementallyAndHandlesEmptyFiles(@TempDir Path tempDir) throws Exception {
        TableDef table = new TableDef(
                TableId.of("app", "stream_test"),
                List.of(
                        ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("payload", LogicalType.STRING).nullable(true).build()
                ),
                List.of("id"), List.of(), List.of(), List.of()
        );

        Path csv = tempDir.resolve("stream.csv");
        StringBuilder sb = new StringBuilder("id,payload\n");
        for (int i = 1; i <= 50; i++) {
            sb.append(i).append(",\"  row ").append(i).append("\nsecond line  \"\n");
        }
        Files.writeString(csv, sb.toString(), StandardCharsets.UTF_8);

        List<Map<String, Object>> streamed = new ArrayList<>();
        AtomicInteger seen = new AtomicInteger();
        SeedFileLoader.streamCsv(csv, table, row -> {
            int idx = seen.incrementAndGet();
            assertThat(row.get("id")).isEqualTo(idx);
            assertThat(row.get("payload")).isEqualTo("  row " + idx + "\nsecond line  ");
            streamed.add(row);
        });
        assertThat(streamed).hasSize(50);

        // Completely empty file returns empty results cleanly
        Path emptyCsv = tempDir.resolve("empty.csv");
        Files.writeString(emptyCsv, "", StandardCharsets.UTF_8);
        assertThat(SeedFileLoader.loadCsv(emptyCsv, table)).isEmpty();
        assertThat(SeedFileLoader.loadRawCsv(emptyCsv)).isEmpty();

        // Direct null / empty / NULL / untrimmed string checks on coerce(...)
        assertThat(SeedFileLoader.coerce(null, LogicalType.STRING)).isNull();
        assertThat(SeedFileLoader.coerce("", LogicalType.STRING)).isNull();
        assertThat(SeedFileLoader.coerce("null", LogicalType.STRING)).isNull();
        assertThat(SeedFileLoader.coerce("  padded  ", LogicalType.CHAR)).isEqualTo("  padded  ");
        assertThat(SeedFileLoader.coerce("  {\"a\": 1}  ", LogicalType.JSON)).isEqualTo("  {\"a\": 1}  ");
    }

    private static TableDef sampleTable() {
        return new TableDef(
                TableId.of("app", "seed_items"),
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
    }
}
