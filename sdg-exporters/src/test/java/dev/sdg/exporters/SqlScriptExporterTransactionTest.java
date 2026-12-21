package dev.sdg.exporters;

import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class SqlScriptExporterTransactionTest {

    @Test
    void postgresqlChunkedTransactionsPairBeginAndCommitOneToOneWithZeroBareCommits() throws Exception {
        TableDef emptyTbl = notesTable("empty_notes");
        TableDef notes = notesTable("notes");
        Map<String, StringWriter> mem = new LinkedHashMap<>();

        try (SqlScriptExporter exp = SqlScriptExporter.inMemory(DialectType.POSTGRESQL, Map.of(), 2, mem)) {
            exp.onTableStart(emptyTbl, TableMode.GENERATE);
            exp.onTableEnd(emptyTbl, 0);

            exp.onTableStart(notes, TableMode.GENERATE);
            for (int i = 1; i <= 5; i++) {
                exp.onRow(new GeneratedRow(notes.id(), i - 1, Map.of("id", i, "body", "row-" + i), null));
            }
            exp.onTableEnd(notes, 5);

            exp.onDeferredUpdate(notes.id(), Map.of("id", 1), Map.of("body", "updated"));
        }

        String sql = mem.get("seed.sql").toString();
        // 5 rows at commitInterval=2 -> 3 pairs (2 + 2 + 1), plus 1 pair for deferred update = 4 pairs
        assertBalancedTransactions(sql, "BEGIN;", "COMMIT;", 4);
    }

    @Test
    void mysqlChunkedTransactionsUseStartTransactionAndNeutralizeHostilePayloads() throws Exception {
        TableDef notes = notesTable("notes");
        Map<String, StringWriter> mem = new LinkedHashMap<>();

        try (SqlScriptExporter exp = SqlScriptExporter.inMemory(DialectType.MYSQL, Map.of(), 2, mem)) {
            exp.onTableStart(notes, TableMode.GENERATE);
            exp.onRow(new GeneratedRow(notes.id(), 0, Map.of("id", 1, "body", "x\\'); DROP TABLE notes; -- "), null));
            exp.onRow(new GeneratedRow(notes.id(), 1, Map.of("id", 2, "body", "trailing\\"), null));
            exp.onRow(new GeneratedRow(notes.id(), 2, Map.of("id", 3, "body", "ctrl\u0000\r\n\u001aend"), null));
            exp.onTableEnd(notes, 3);

            exp.onDeferredUpdate(notes.id(), Map.of("id", 1), Map.of("body", "upd\\'); -- "));
        }

        String sql = mem.get("seed.sql").toString();
        assertBalancedTransactions(sql, "START TRANSACTION;", "COMMIT;", 3);
        assertThat(sql.lines().map(String::trim)).doesNotContain("BEGIN;");
        assertThat(sql)
                .contains("'x\\\\''); DROP TABLE notes; -- '")
                .contains("'trailing\\\\'")
                .contains("'ctrl\\0\\r\\n\\Zend'")
                .contains("'upd\\\\''); -- '");
    }

    @Test
    void sqlServerChunkedTransactionsPairBeginAndCommitTransaction() throws Exception {
        TableDef notes = notesTable("notes");
        Map<String, StringWriter> mem = new LinkedHashMap<>();

        try (SqlScriptExporter exp = SqlScriptExporter.inMemory(DialectType.SQL_SERVER, Map.of(), 2, mem)) {
            exp.onTableStart(notes, TableMode.GENERATE);
            exp.onRow(new GeneratedRow(notes.id(), 0, Map.of("id", 1, "body", "a"), null));
            exp.onRow(new GeneratedRow(notes.id(), 1, Map.of("id", 2, "body", "b"), null));
            exp.onRow(new GeneratedRow(notes.id(), 2, Map.of("id", 3, "body", "c"), null));
            exp.onTableEnd(notes, 3);

            exp.onDeferredUpdate(notes.id(), Map.of("id", 1), Map.of("body", "d"));
        }

        String sql = mem.get("seed.sql").toString();
        assertBalancedTransactions(sql, "BEGIN TRANSACTION;", "COMMIT TRANSACTION;", 3);
        assertThat(sql.lines().map(String::trim)).doesNotContain("COMMIT;");
    }

    @Test
    void db2AndOracleUseImplicitTransactionsWithoutExplicitBegin() throws Exception {
        TableDef notes = notesTable("notes");

        for (DialectType dt : new DialectType[]{DialectType.DB2_LUW, DialectType.DB2_ZOS, DialectType.ORACLE}) {
            Map<String, StringWriter> mem = new LinkedHashMap<>();
            try (SqlScriptExporter exp = SqlScriptExporter.inMemory(dt, Map.of(), 2, mem)) {
                exp.onTableStart(notes, TableMode.GENERATE);
                exp.onRow(new GeneratedRow(notes.id(), 0, Map.of("id", 1, "body", "a"), null));
                exp.onRow(new GeneratedRow(notes.id(), 1, Map.of("id", 2, "body", "b"), null));
                exp.onRow(new GeneratedRow(notes.id(), 2, Map.of("id", 3, "body", "c"), null));
                exp.onTableEnd(notes, 3);

                exp.onDeferredUpdate(notes.id(), Map.of("id", 1), Map.of("body", "d"));
            }

            List<String> lines = mem.get("seed.sql").toString().lines().map(String::trim).toList();
            assertThat(lines)
                    .as("Implicit transaction dialect %s must not emit explicit BEGIN", dt)
                    .doesNotContain("BEGIN;", "START TRANSACTION;", "BEGIN TRANSACTION;");
            long commits = lines.stream().filter("COMMIT;"::equals).count();
            assertThat(commits).as("Commit count for %s", dt).isEqualTo(3);
        }
    }

    @Test
    void singleAtomicTransactionModeWrapsAllTablesAndDeferredUpdatesInOneTransaction() throws Exception {
        TableDef users = notesTable("users");
        TableDef orders = notesTable("orders");

        for (DialectType dt : DialectType.values()) {
            Map<String, StringWriter> mem = new LinkedHashMap<>();
            try (SqlScriptExporter exp = SqlScriptExporter.inMemory(dt, Map.of(), 0, mem)) {
                exp.onTableStart(users, TableMode.GENERATE);
                exp.onRow(new GeneratedRow(users.id(), 0, Map.of("id", 1, "body", "u1"), null));
                exp.onRow(new GeneratedRow(users.id(), 1, Map.of("id", 2, "body", "u2"), null));
                exp.onTableEnd(users, 2);

                exp.onTableStart(orders, TableMode.GENERATE);
                exp.onRow(new GeneratedRow(orders.id(), 0, Map.of("id", 10, "body", "o1"), null));
                exp.onRow(new GeneratedRow(orders.id(), 1, Map.of("id", 20, "body", "o2"), null));
                exp.onTableEnd(orders, 2);

                exp.onDeferredUpdate(users.id(), Map.of("id", 1), Map.of("body", "u1-upd"));
                exp.onDeferredUpdate(orders.id(), Map.of("id", 10), Map.of("body", "o1-upd"));
            }

            String sql = mem.get("seed.sql").toString();
            String expectedBegin = SqlScriptExporter.beginTransactionStatement(dt);
            String expectedCommit = SqlScriptExporter.commitTransactionStatement(dt).trim();

            if (expectedBegin != null) {
                assertBalancedTransactions(sql, expectedBegin.trim(), expectedCommit, 1);
            } else {
                List<String> lines = sql.lines().map(String::trim).toList();
                assertThat(lines).doesNotContain("BEGIN;", "START TRANSACTION;", "BEGIN TRANSACTION;");
                assertThat(lines.stream().filter(expectedCommit::equals).count()).isEqualTo(1);
            }
            assertThat(sql.lastIndexOf(expectedCommit))
                    .as("Single atomic COMMIT must appear after all deferred UPDATEs for %s", dt)
                    .isGreaterThan(sql.lastIndexOf("UPDATE "));
        }
    }

    @Test
    void perTableModeWrapsTableAndChunkedDeferredUpdatesCleanly(@TempDir Path tempDir) throws Exception {
        TableDef notes = notesTable("notes");

        try (SqlScriptExporter exp = new SqlScriptExporter(tempDir, DialectType.POSTGRESQL, false, 2)) {
            exp.onTableStart(notes, TableMode.GENERATE);
            exp.onRow(new GeneratedRow(notes.id(), 0, Map.of("id", 1, "body", "a"), null));
            exp.onRow(new GeneratedRow(notes.id(), 1, Map.of("id", 2, "body", "b"), null));
            exp.onRow(new GeneratedRow(notes.id(), 2, Map.of("id", 3, "body", "c"), null));
            exp.onTableEnd(notes, 3);

            exp.onDeferredUpdate(notes.id(), Map.of("id", 1), Map.of("body", "u1"));
            exp.onDeferredUpdate(notes.id(), Map.of("id", 2), Map.of("body", "u2"));
            exp.onDeferredUpdate(notes.id(), Map.of("id", 3), Map.of("body", "u3"));
        }

        String tableSql = Files.readString(tempDir.resolve("app.notes.sql"), StandardCharsets.UTF_8);
        String deferredSql = Files.readString(tempDir.resolve("deferred_updates.sql"), StandardCharsets.UTF_8);

        assertBalancedTransactions(tableSql, "BEGIN;", "COMMIT;", 2);
        assertBalancedTransactions(deferredSql, "BEGIN;", "COMMIT;", 2);
    }

    @Test
    void mysqlEmitsSetNamesUtf8mb4OncePerFileInSingleFileAndPerTableModes(@TempDir Path tempDir) throws Exception {
        TableDef users = notesTable("users");
        TableDef orders = notesTable("orders");

        // Single-file mode: emitted once right after header comment and before START TRANSACTION / INSERT
        Map<String, StringWriter> mem = new LinkedHashMap<>();
        try (SqlScriptExporter exp = SqlScriptExporter.inMemory(DialectType.MYSQL, Map.of(), 10, mem)) {
            exp.onTableStart(users, TableMode.GENERATE);
            exp.onRow(new GeneratedRow(users.id(), 0, Map.of("id", 1, "body", "🚀 日本語"), null));
            exp.onTableEnd(users, 1);

            exp.onTableStart(orders, TableMode.GENERATE);
            exp.onRow(new GeneratedRow(orders.id(), 0, Map.of("id", 2, "body", "café"), null));
            exp.onTableEnd(orders, 1);
        }
        String singleSql = mem.get("seed.sql").toString();
        assertThat(singleSql.lines().filter("SET NAMES utf8mb4;"::equals).count()).isEqualTo(1);
        assertThat(singleSql.indexOf("SET NAMES utf8mb4;"))
                .isGreaterThan(singleSql.indexOf("-- Generated by Synthetic Data Generator"))
                .isLessThan(singleSql.indexOf("START TRANSACTION;"))
                .isLessThan(singleSql.indexOf("INSERT INTO "));

        // Per-table mode: emitted once in each MySQL table file right after -- Table: header
        try (SqlScriptExporter exp = new SqlScriptExporter(tempDir, DialectType.MYSQL, false, 10)) {
            exp.onTableStart(users, TableMode.GENERATE);
            exp.onRow(new GeneratedRow(users.id(), 0, Map.of("id", 1, "body", "🚀"), null));
            exp.onTableEnd(users, 1);

            exp.onTableStart(orders, TableMode.GENERATE);
            exp.onRow(new GeneratedRow(orders.id(), 0, Map.of("id", 2, "body", "日本語"), null));
            exp.onTableEnd(orders, 1);
        }
        for (String fileName : List.of("app.users.sql", "app.orders.sql")) {
            String perTableSql = Files.readString(tempDir.resolve(fileName), StandardCharsets.UTF_8);
            assertThat(perTableSql.lines().filter("SET NAMES utf8mb4;"::equals).count()).isEqualTo(1);
            assertThat(perTableSql.indexOf("SET NAMES utf8mb4;"))
                    .isGreaterThan(perTableSql.indexOf("-- Table: "))
                    .isLessThan(perTableSql.indexOf("START TRANSACTION;"))
                    .isLessThan(perTableSql.indexOf("INSERT INTO "));
        }

        // Non-MySQL dialect must NOT emit SET NAMES utf8mb4;
        Map<String, StringWriter> pgMem = new LinkedHashMap<>();
        try (SqlScriptExporter exp = SqlScriptExporter.inMemory(DialectType.POSTGRESQL, Map.of(), 10, pgMem)) {
            exp.onTableStart(users, TableMode.GENERATE);
            exp.onRow(new GeneratedRow(users.id(), 0, Map.of("id", 1, "body", "ok"), null));
            exp.onTableEnd(users, 1);
        }
        assertThat(pgMem.get("seed.sql").toString()).doesNotContain("SET NAMES utf8mb4;");
    }

    @Test
    void sqlServerScriptEmitsUnicodeNLiteralsForNvarcharAndNonAsciiValues() throws Exception {
        TableId tid = TableId.of("dbo", "messages");
        TableDef messages = new TableDef(
                tid,
                List.of(
                        ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("ascii_code", LogicalType.STRING).rawSqlType("VARCHAR(40)").nullable(true).build(),
                        ColumnDef.builder("title", LogicalType.STRING).rawSqlType("NVARCHAR(120)").nullable(true).build()
                ),
                List.of("id"),
                List.of(),
                List.of(),
                List.of()
        );
        Map<String, StringWriter> mem = new LinkedHashMap<>();
        try (SqlScriptExporter exp = SqlScriptExporter.inMemory(DialectType.SQL_SERVER, Map.of(), 10, mem)) {
            exp.onTableStart(messages, TableMode.GENERATE);
            exp.onRow(new GeneratedRow(tid, 0, Map.of("id", 1, "ascii_code", "ASCII-01", "title", "Plain Title"), null));
            exp.onRow(new GeneratedRow(tid, 1, Map.of("id", 2, "ascii_code", "café", "title", "🚀 日本語 O'Reilly"), null));
            exp.onTableEnd(messages, 2);
        }

        String sql = mem.get("seed.sql").toString();
        assertThat(sql)
                .doesNotContain("SET NAMES utf8mb4;")
                .contains("VALUES (1, 'ASCII-01', N'Plain Title');")
                .contains("VALUES (2, N'café', N'🚀 日本語 O''Reilly');");
    }

    private static TableDef notesTable(String name) {
        TableId tid = TableId.of("app", name);
        return new TableDef(
                tid,
                List.of(
                        ColumnDef.builder("id", LogicalType.INTEGER).nullable(false).build(),
                        ColumnDef.builder("body", LogicalType.STRING).nullable(true).build()
                ),
                List.of("id"),
                List.of(),
                List.of(),
                List.of()
        );
    }

    private static void assertBalancedTransactions(
            String sql,
            String expectedBegin,
            String expectedCommit,
            int expectedPairs
    ) {
        boolean open = false;
        int stmtsInTxn = 0;
        int begins = 0;
        int commits = 0;

        for (String rawLine : sql.lines().toList()) {
            String line = rawLine.trim();
            if (line.equals(expectedBegin)) {
                assertThat(open).as("Nested %s without prior %s in:\n%s", expectedBegin, expectedCommit, sql).isFalse();
                open = true;
                stmtsInTxn = 0;
                begins++;
            } else if (line.startsWith("INSERT INTO ") || line.startsWith("UPDATE ")) {
                assertThat(open).as("DML statement outside open transaction: %s", line).isTrue();
                stmtsInTxn++;
            } else if (line.equals(expectedCommit)) {
                assertThat(open).as("Bare %s with no open transaction in:\n%s", expectedCommit, sql).isTrue();
                assertThat(stmtsInTxn).as("Empty transaction before %s in:\n%s", expectedCommit, sql).isGreaterThan(0);
                open = false;
                commits++;
            }
        }
        assertThat(open).as("Unclosed transaction at end of script:\n%s", sql).isFalse();
        assertThat(begins).isEqualTo(expectedPairs);
        assertThat(commits).isEqualTo(expectedPairs);
    }
}
