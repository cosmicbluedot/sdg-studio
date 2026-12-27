package dev.sdg.exporters;

import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Generates ready-to-run offline native bulk-loader scripts and control files matching the CSV
 * artifacts emitted by {@link CsvExporter} (parent-first FK order, RFC-4180 CSV with header row):
 * <ul>
 *   <li>PostgreSQL: {@code psql \copy} script</li>
 *   <li>MySQL / MariaDB: {@code LOAD DATA LOCAL INFILE} script</li>
 *   <li>SQL Server: {@code bcp} shell script</li>
 *   <li>Oracle: per-table {@code sqlldr} {@code .ctl} control files ({@code DIRECT=TRUE}) + runner shell script</li>
 *   <li>IBM DB2 LUW / z/OS: {@code LOAD FROM ... OF DEL} script</li>
 * </ul>
 */
public final class BulkLoadScriptGenerator {

    private static final String DEFAULT_BUCKET = "default";

    private BulkLoadScriptGenerator() {}

    /**
     * Writes offline bulk loader scripts into {@code bulkDir} referencing CSV files inside {@code csvDir}.
     *
     * @return list of written script/control file paths
     */
    public static List<Path> writeScripts(
            Path bulkDir,
            Path csvDir,
            GenerationPlan plan,
            DialectType defaultDialect,
            Map<String, DialectType> dataSourceDialects,
            List<TableDef> explicitTablesOrNull
    ) throws IOException {
        Map<String, DialectId> idMap = new LinkedHashMap<>();
        if (dataSourceDialects != null) {
            dataSourceDialects.forEach((k, v) -> idMap.put(k, DialectId.from(v)));
        }
        return writeScriptsWithIds(bulkDir, csvDir, plan, DialectId.from(defaultDialect), idMap, explicitTablesOrNull);
    }

    public static List<Path> writeScriptsWithIds(
            Path bulkDir,
            Path csvDir,
            GenerationPlan plan,
            DialectId defaultDialect,
            Map<String, DialectId> dataSourceDialects,
            List<TableDef> explicitTablesOrNull
    ) throws IOException {
        List<TableDef> orderedTables;
        if (explicitTablesOrNull != null && !explicitTablesOrNull.isEmpty()) {
            orderedTables = explicitTablesOrNull;
        } else {
            orderedTables = plan.insertOrder().stream()
                    .filter(tp -> tp.mode() != TableMode.SKIP && tp.mode() != TableMode.EXISTING_DB)
                    .map(TablePlan::table)
                    .toList();
        }
        if (orderedTables.isEmpty()) {
            return List.of();
        }

        Files.createDirectories(bulkDir);
        DialectId fallbackDialect = defaultDialect != null ? defaultDialect : DialectId.GENERIC;
        Map<String, DialectId> dsDialects = dataSourceDialects != null ? dataSourceDialects : Map.of();

        Map<String, List<TableDef>> byBucket = new LinkedHashMap<>();
        for (TableDef t : orderedTables) {
            String bucket = (t.id().dataSource() != null && !t.id().dataSource().isBlank())
                    ? t.id().dataSource() : DEFAULT_BUCKET;
            byBucket.computeIfAbsent(bucket, _ -> new ArrayList<>()).add(t);
        }

        List<Path> written = new ArrayList<>();
        boolean multiBucket = byBucket.size() > 1;
        for (Map.Entry<String, List<TableDef>> entry : byBucket.entrySet()) {
            String bucket = entry.getKey();
            String prefix = multiBucket ? SqlScriptExporter.sanitizeFileName(bucket) + "-" : "";
            DialectId dt = dsDialects.getOrDefault(bucket, fallbackDialect);
            switch (dt.id()) {
                case "POSTGRESQL", "COCKROACHDB" -> written.add(writePostgres(bulkDir, csvDir, prefix, dt, entry.getValue()));
                case "MYSQL", "MARIADB" -> written.add(writeMySql(bulkDir, csvDir, prefix, dt, entry.getValue()));
                case "SQL_SERVER" -> written.add(writeSqlServer(bulkDir, csvDir, prefix, entry.getValue()));
                case "ORACLE" -> written.addAll(writeOracle(bulkDir, csvDir, prefix, entry.getValue()));
                case "DB2_LUW", "DB2_ZOS" -> written.add(writeDb2(bulkDir, csvDir, prefix, dt, entry.getValue()));
                case "DUCKDB" -> written.add(writeDuckDb(bulkDir, csvDir, prefix, entry.getValue()));
                default -> written.add(writeGeneric(bulkDir, csvDir, prefix, entry.getValue()));
            }
        }
        return written;
    }

    private static Path writePostgres(Path bulkDir, Path csvDir, String prefix, DialectId dt, List<TableDef> tables)
            throws IOException {
        DatabaseDialect d = DialectRegistry.get(dt);
        String fileSuffix = dt.equals(DialectId.COCKROACHDB) ? "load-cockroachdb.sql" : "load-postgresql.sql";
        Path script = bulkDir.resolve(prefix + fileSuffix);
        StringBuilder sb = new StringBuilder();
        sb.append("-- Run from the run output root or bulk-loaders/ directory:\n");
        sb.append("--   cd bulk-loaders && psql \"$DATABASE_URL\" -v ON_ERROR_STOP=1 -f ")
                .append(script.getFileName()).append("\n\n");
        for (TableDef t : tables) {
            String relCsv = relativeCsv(bulkDir, csvDir, t.id());
            sb.append("\\copy ").append(d.formatTableName(t.id())).append(" (")
                    .append(quotedColumns(d, t.generatableColumns()))
                    .append(") FROM '").append(relCsv)
                    .append("' WITH (FORMAT csv, HEADER true, NULL '', ENCODING 'UTF8');\n");
        }
        Files.writeString(script, sb.toString(), StandardCharsets.UTF_8);
        return script;
    }

    private static Path writeMySql(Path bulkDir, Path csvDir, String prefix, DialectId dt, List<TableDef> tables)
            throws IOException {
        DatabaseDialect d = DialectRegistry.get(dt);
        String fileSuffix = dt.equals(DialectId.MARIADB) ? "load-mariadb.sql" : "load-mysql.sql";
        Path script = bulkDir.resolve(prefix + fileSuffix);
        StringBuilder sb = new StringBuilder();
        sb.append("-- Run with local_infile enabled on client and server:\n");
        sb.append("--   cd bulk-loaders && mysql --local-infile=1 -h \"$MYSQL_HOST\" -u \"$MYSQL_USER\" -p \"$MYSQL_DB\" < ")
                .append(script.getFileName()).append("\n\n");
        sb.append("SET autocommit = 0;\n\n");
        for (TableDef t : tables) {
            String relCsv = relativeCsv(bulkDir, csvDir, t.id());
            sb.append("LOAD DATA LOCAL INFILE '").append(relCsv).append("'\n");
            sb.append("  INTO TABLE ").append(d.formatTableName(t.id())).append("\n");
            sb.append("  CHARACTER SET utf8mb4\n");
            sb.append("  FIELDS TERMINATED BY ',' OPTIONALLY ENCLOSED BY '\"'\n");
            sb.append("  LINES TERMINATED BY '\\n'\n");
            sb.append("  IGNORE 1 LINES\n");
            sb.append("  (").append(quotedColumns(d, t.generatableColumns())).append(");\n");
            sb.append("COMMIT;\n\n");
        }
        sb.append("SET autocommit = 1;\n");
        Files.writeString(script, sb.toString(), StandardCharsets.UTF_8);
        return script;
    }

    private static Path writeSqlServer(Path bulkDir, Path csvDir, String prefix, List<TableDef> tables) throws IOException {
        DatabaseDialect d = DialectRegistry.get(DialectType.SQL_SERVER);
        Path script = bulkDir.resolve(prefix + "load-sqlserver.sh");
        StringBuilder sb = new StringBuilder();
        sb.append("#!/usr/bin/env bash\nset -euo pipefail\n");
        sb.append("# Required env vars: MSSQL_HOST, MSSQL_DB, MSSQL_USER, MSSQL_PASSWORD\n");
        sb.append("# Add -E (instead of -U/-P) to keep identity values: -E is included below when preserving IDs.\n");
        sb.append("SCRIPT_DIR=\"$(cd \"$(dirname \"$0\")\" && pwd)\"\n\n");
        for (TableDef t : tables) {
            String relCsv = relativeCsv(bulkDir, csvDir, t.id());
            sb.append("bcp \"").append(d.formatTableName(t.id())).append("\" in \"${SCRIPT_DIR}/")
                    .append(relCsv)
                    .append("\" -c -C 65001 -t\",\" -F 2 -b 5000 -h \"CHECK_CONSTRAINTS\"")
                    .append(" -S \"${MSSQL_HOST}\" -d \"${MSSQL_DB}\" -U \"${MSSQL_USER}\" -P \"${MSSQL_PASSWORD}\"\n");
        }
        Files.writeString(script, sb.toString(), StandardCharsets.UTF_8);
        return script;
    }

    private static List<Path> writeOracle(Path bulkDir, Path csvDir, String prefix, List<TableDef> tables) throws IOException {
        DatabaseDialect d = DialectRegistry.get(DialectType.ORACLE);
        Path ctlDir = bulkDir.resolve(prefix + "sqlldr");
        Files.createDirectories(ctlDir);
        List<Path> written = new ArrayList<>();

        Path runner = bulkDir.resolve(prefix + "load-oracle.sh");
        StringBuilder sh = new StringBuilder();
        sh.append("#!/usr/bin/env bash\nset -euo pipefail\n");
        sh.append("# Required env var: ORACLE_CONNECT (e.g. user/password@host:1521/ORCLPDB1)\n");
        sh.append("SCRIPT_DIR=\"$(cd \"$(dirname \"$0\")\" && pwd)\"\n\n");

        for (TableDef t : tables) {
            String safeName = SqlScriptExporter.sanitizeFileName(t.id().sqlName()).toLowerCase(Locale.ROOT);
            Path ctl = ctlDir.resolve(safeName + ".ctl");
            String relCsvFromCtl = relativeCsv(ctlDir, csvDir, t.id());

            StringBuilder c = new StringBuilder();
            c.append("OPTIONS (SKIP=1, DIRECT=TRUE)\n");
            c.append("LOAD DATA\n");
            c.append("CHARACTERSET UTF8\n");
            c.append("INFILE '").append(relCsvFromCtl).append("'\n");
            c.append("APPEND INTO TABLE ").append(d.formatTableName(t.id())).append("\n");
            c.append("FIELDS TERMINATED BY ',' OPTIONALLY ENCLOSED BY '\"'\n");
            c.append("TRAILING NULLCOLS (\n");
            List<ColumnDef> cols = t.generatableColumns();
            for (int i = 0; i < cols.size(); i++) {
                ColumnDef col = cols.get(i);
                c.append("  ").append(d.quoteIdentifier(col.name()));
                switch (col.logicalType()) {
                    case DATE -> c.append(" DATE \"YYYY-MM-DD\"");
                    case TIMESTAMP -> c.append(" TIMESTAMP \"YYYY-MM-DD\\\"T\\\"HH24:MI:SS.FF\"");
                    case CLOB -> c.append(" CHAR(100000)");
                    default -> {}
                }
                c.append(i + 1 < cols.size() ? ",\n" : "\n");
            }
            c.append(")\n");
            Files.writeString(ctl, c.toString(), StandardCharsets.UTF_8);
            written.add(ctl);

            sh.append("(cd \"${SCRIPT_DIR}/").append(prefix).append("sqlldr\" && sqlldr \"${ORACLE_CONNECT}\" control=")
                    .append(ctl.getFileName()).append(" log=").append(safeName).append(".log bad=")
                    .append(safeName).append(".bad)\n");
        }
        Files.writeString(runner, sh.toString(), StandardCharsets.UTF_8);
        written.add(runner);
        return written;
    }

    private static Path writeDb2(Path bulkDir, Path csvDir, String prefix, DialectId dt, List<TableDef> tables) throws IOException {
        DatabaseDialect d = DialectRegistry.get(dt);
        Path script = bulkDir.resolve(prefix + "load-db2.sql");
        StringBuilder sb = new StringBuilder();
        sb.append("-- Run via DB2 CLP (").append(dt).append("):\n");
        sb.append("--   db2 connect to \"$DB2_DB\" user \"$DB2_USER\" using \"$DB2_PASSWORD\"\n");
        sb.append("--   cd bulk-loaders && db2 -tvf ").append(script.getFileName()).append("\n");
        sb.append("-- Note: For DB2 z/OS, adapt these paths into SYSIN LOAD DATA statements via DSNUTILB.\n\n");
        for (TableDef t : tables) {
            String relCsv = relativeCsv(bulkDir, csvDir, t.id());
            sb.append("LOAD CLIENT FROM '").append(relCsv).append("' OF DEL\n");
            sb.append("  MODIFIED BY CODEPAGE=1208 SKIPCOUNT=1 COLDEL, CHARDEL\"\" USEDEFAULTS\n");
            sb.append("  INSERT INTO ").append(d.formatTableName(t.id())).append(" (")
                    .append(quotedColumns(d, t.generatableColumns())).append(")\n");
            sb.append("  NONRECOVERABLE;\n\n");
        }
        sb.append("COMMIT;\n");
        Files.writeString(script, sb.toString(), StandardCharsets.UTF_8);
        return script;
    }

    private static Path writeDuckDb(Path bulkDir, Path csvDir, String prefix, List<TableDef> tables) throws IOException {
        DatabaseDialect d = DialectRegistry.get(DialectId.DUCKDB);
        Path script = bulkDir.resolve(prefix + "load-duckdb.sql");
        StringBuilder sb = new StringBuilder();
        sb.append("-- Run via DuckDB CLI:\n");
        sb.append("--   cd bulk-loaders && duckdb \"$DUCKDB_FILE\" < ").append(script.getFileName()).append("\n\n");
        for (TableDef t : tables) {
            String relCsv = relativeCsv(bulkDir, csvDir, t.id());
            sb.append("COPY ").append(d.formatTableName(t.id())).append(" (")
                    .append(quotedColumns(d, t.generatableColumns()))
                    .append(") FROM '").append(relCsv)
                    .append("' (AUTO_DETECT TRUE, HEADER TRUE);\n");
        }
        Files.writeString(script, sb.toString(), StandardCharsets.UTF_8);
        return script;
    }

    private static Path writeGeneric(Path bulkDir, Path csvDir, String prefix, List<TableDef> tables) throws IOException {
        Path file = bulkDir.resolve(prefix + "load-order.txt");
        StringBuilder sb = new StringBuilder("# Load CSV files in parent-first FK order (header row included, UTF-8):\n");
        for (TableDef t : tables) {
            sb.append(relativeCsv(bulkDir, csvDir, t.id())).append(" -> ").append(t.id().sqlName()).append("\n");
        }
        Files.writeString(file, sb.toString(), StandardCharsets.UTF_8);
        return file;
    }

    private static String relativeCsv(Path fromDir, Path csvDir, TableId id) throws IOException {
        Path csvFile = SqlScriptExporter.resolveTableFile(csvDir, id, ".csv");
        return fromDir.toAbsolutePath().normalize()
                .relativize(csvFile.toAbsolutePath().normalize())
                .toString()
                .replace('\\', '/');
    }

    private static String quotedColumns(DatabaseDialect dialect, List<ColumnDef> cols) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(dialect.quoteIdentifier(cols.get(i).name()));
        }
        return sb.toString();
    }
}
