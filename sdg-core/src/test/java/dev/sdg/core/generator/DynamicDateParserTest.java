package dev.sdg.core.generator;

import dev.sdg.core.config.*;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.schema.SchemaModel;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DynamicDateParserTest {

    @Test
    void parsesIsoAndDynamicDateExpressions() {
        LocalDate ref = LocalDate.of(2026, 12, 10);
        LocalDateTime refTs = LocalDateTime.of(2026, 12, 10, 14, 30, 0);

        assertThat(DynamicDateParser.parseDate("2025-06-15", ref)).isEqualTo(LocalDate.of(2025, 6, 15));
        assertThat(DynamicDateParser.parseDate("TODAY", ref)).isEqualTo(LocalDate.of(2026, 12, 10));
        assertThat(DynamicDateParser.parseDate("CURRENT_DATE - 1", ref)).isEqualTo(LocalDate.of(2026, 12, 9));
        assertThat(DynamicDateParser.parseDate("TODAY-1d", ref)).isEqualTo(LocalDate.of(2026, 12, 9));
        assertThat(DynamicDateParser.parseDate("TODAY-5m", ref)).isEqualTo(LocalDate.of(2026, 7, 10));
        assertThat(DynamicDateParser.parseDate("TODAY - 5 months", ref)).isEqualTo(LocalDate.of(2026, 7, 10));
        assertThat(DynamicDateParser.parseDate("TODAY + 30d", ref)).isEqualTo(LocalDate.of(2027, 1, 9));
        assertThat(DynamicDateParser.parseDate("TODAY - 1y + 10d", ref)).isEqualTo(LocalDate.of(2025, 12, 20));
        assertThat(DynamicDateParser.parseDate("START_OF_MONTH - 3m", ref)).isEqualTo(LocalDate.of(2026, 9, 1));
        assertThat(DynamicDateParser.parseDate("END_OF_YEAR", ref)).isEqualTo(LocalDate.of(2026, 12, 31));

        assertThat(DynamicDateParser.parseDateTime("NOW-24h", refTs, LocalTime.MIDNIGHT))
                .isEqualTo(LocalDateTime.of(2026, 12, 9, 14, 30, 0));
        assertThat(DynamicDateParser.isValid("TODAY-5m")).isTrue();
        assertThat(DynamicDateParser.isValid("NOT_A_DATE")).isFalse();
    }

    @Test
    void generatesDeterministicDynamicDatesWithReferenceDate() throws Exception {
        String ddl = """
                CREATE TABLE APP.EVENTS (
                    ID INT PRIMARY KEY,
                    EVENT_DATE DATE NOT NULL,
                    BATCH_DATE DATE NOT NULL,
                    CREATED_TS TIMESTAMP NOT NULL,
                    LEGACY_DT INT NOT NULL
                );
                """;
        SchemaModel schema = new DdlSchemaParser().parse(ddl, DialectType.GENERIC);

        ProjectConfig cfg = new ProjectConfig();
        cfg.setSeed(42L);
        cfg.setReferenceDate("2026-12-10");
        TableConfig tc = new TableConfig();
        tc.setRows(25);

        ColumnRuleConfig rangeDate = new ColumnRuleConfig();
        rangeDate.setType(GeneratorType.RANGE);
        rangeDate.setStartDate("TODAY-5m");
        rangeDate.setEndDate("TODAY-1d");
        tc.getColumns().put("EVENT_DATE", rangeDate);

        ColumnRuleConfig fixedYesterday = new ColumnRuleConfig();
        fixedYesterday.setType(GeneratorType.CONSTANT);
        fixedYesterday.setConstantValue("TODAY-1d");
        tc.getColumns().put("BATCH_DATE", fixedYesterday);

        ColumnRuleConfig tsRange = new ColumnRuleConfig();
        tsRange.setType(GeneratorType.RANGE);
        tsRange.setStartDate("NOW-24h");
        tsRange.setEndDate("NOW");
        tc.getColumns().put("CREATED_TS", tsRange);

        ColumnRuleConfig legacy = new ColumnRuleConfig();
        legacy.setType(GeneratorType.LEGACY_DATE);
        legacy.setFormat("yyyyMMdd");
        legacy.setStartDate("TODAY-5m");
        legacy.setEndDate("TODAY");
        tc.getColumns().put("LEGACY_DT", legacy);

        cfg.getTables().put("APP.EVENTS", tc);

        List<GeneratedRow> rows = new ArrayList<>();
        new SyntheticDataGenerator().generate(schema, cfg, new RowSink() {
            @Override
            public void onRow(GeneratedRow row) {
                rows.add(row);
            }
        }, Path.of("."), ExistingKeyProvider.EMPTY);

        assertThat(rows).hasSize(25);
        LocalDate minExpected = LocalDate.of(2026, 7, 10);
        LocalDate maxExpected = LocalDate.of(2026, 12, 9);
        for (GeneratedRow row : rows) {
            LocalDate eventDate = (LocalDate) row.get("EVENT_DATE");
            LocalDate batchDate = (LocalDate) row.get("BATCH_DATE");
            LocalDateTime createdTs = (LocalDateTime) row.get("CREATED_TS");
            int legacyDt = (Integer) row.get("LEGACY_DT");

            assertThat(eventDate).isBetween(minExpected, maxExpected);
            assertThat(batchDate).isEqualTo(LocalDate.of(2026, 12, 9));
            assertThat(createdTs).isBetween(
                    LocalDateTime.of(2026, 12, 9, 12, 0, 0),
                    LocalDateTime.of(2026, 12, 10, 12, 0, 0)
            );
            assertThat(legacyDt).isBetween(20260710, 20261210);
        }

        // Invalid expression caught by config validation
        rangeDate.setStartDate("INVALID_EXPR");
        List<String> issues = new ProjectConfigLoader().validate(schema, cfg);
        assertThat(issues).anyMatch(msg -> msg.contains("Invalid startDate"));
    }
}
