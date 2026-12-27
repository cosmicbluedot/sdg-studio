package dev.sdg.cli;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.parser.DriverLoader;
import dev.sdg.core.parser.JdbcSchemaIntrospector;
import dev.sdg.core.parser.SchemaInputDetector;
import dev.sdg.core.plugin.PluginRegistry;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.security.JdbcSecurityValidator;
import dev.sdg.exporters.BulkLoadReport;
import picocli.CommandLine.Option;
import picocli.CommandLine.ScopeType;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Shared global CLI flags ({@code --json}, {@code --quiet}, {@code --verbose}, {@code --no-color}),
 * ANSI diagnostic styling, TTY-aware progress reporting, and schema loading helpers.
 */
public final class CliContext {

    public static final JsonMapper JSON = JsonMapper.builder().build();

    private static final String RESET = "\u001B[0m";
    private static final String BOLD = "\u001B[1m";
    private static final String DIM = "\u001B[2m";
    private static final String RED = "\u001B[31m";
    private static final String GREEN = "\u001B[32m";
    private static final String YELLOW = "\u001B[33m";
    private static final String INDIGO = "\u001B[34m";
    private static final String CYAN = "\u001B[36m";

    @Option(names = "--json", scope = ScopeType.INHERIT, description = "Emit machine-readable JSON output")
    public boolean json;

    @Option(names = {"-q", "--quiet"}, scope = ScopeType.INHERIT, description = "Suppress informational output")
    public boolean quiet;

    @Option(names = {"-v", "--verbose"}, scope = ScopeType.INHERIT, description = "Show detailed diagnostics and timings")
    public boolean verbose;

    @Option(names = "--no-color", scope = ScopeType.INHERIT, description = "Disable ANSI color escape sequences")
    public boolean noColor;

    @Option(names = "--plugins-dir", scope = ScopeType.INHERIT, description = "Directory containing external SPI plugin JARs")
    public Path pluginsDir;

    public void ensurePluginsLoaded() throws IOException {
        if (pluginsDir != null) {
            PluginRegistry.loadFromDirectory(pluginsDir);
        }
    }

    public boolean colorEnabled() {
        if (noColor || json || quiet) return false;
        String envNoColor = System.getenv("NO_COLOR");
        if (envNoColor != null && !envNoColor.isEmpty()) return false;
        return System.console() != null;
    }

    public String style(String code, String text) {
        return colorEnabled() ? code + text + RESET : text;
    }

    public String bold(String text) { return style(BOLD, text); }
    public String dim(String text) { return style(DIM, text); }
    public String okTag(String text) { return style(GREEN + BOLD, text); }
    public String warnTag(String text) { return style(YELLOW + BOLD, text); }
    public String errTag(String text) { return style(RED + BOLD, text); }
    public String accent(String text) { return style(INDIGO + BOLD, text); }
    public String cyan(String text) { return style(CYAN, text); }

    public void info(String line) {
        if (!quiet && !json) System.out.println(line);
    }

    public void error(String line) {
        if (!json) System.err.println(line);
    }

    public void printJson(Object value) {
        System.out.println(JSON.writerWithDefaultPrettyPrinter().writeValueAsString(value));
    }

    public void printBulkLoadSummary(BulkLoadReport report) {
        if (report == null || report.tables().isEmpty() || quiet || json) return;
        info(String.format("%s [%s]: %d rows in %d ms (%.0f rows/sec)",
                accent("Bulk load"), report.requestedMode(), report.totalRows(), report.durationMs(), report.rowsPerSecond()));
        for (BulkLoadReport.TableLoadStats t : report.tables()) {
            info(String.format("  - %-36s [%-16s] %d rows (%.0f rows/s)%s",
                    t.table(), t.loader(), t.rows(), t.rowsPerSecond(),
                    t.fallbackReason() != null ? " — " + t.fallbackReason() : ""));
        }
    }

    public RowSink progressSink(long expectedTotalRows) {
        if (json || quiet || !colorEnabled() || expectedTotalRows <= 0) {
            return null;
        }
        return new ProgressBarSink(expectedTotalRows);
    }

    private static final class ProgressBarSink implements RowSink {
        private final long total;
        private final AtomicLong emitted = new AtomicLong();
        private final long startNanos = System.nanoTime();
        private final AtomicLong lastDrawNanos = new AtomicLong();
        private volatile String currentTable = "";

        ProgressBarSink(long total) {
            this.total = Math.max(1L, total);
        }

        @Override
        public void onTableStart(dev.sdg.core.schema.TableDef table, dev.sdg.core.config.TableMode mode) {
            this.currentTable = table.id().qualifiedName();
            draw(false);
        }

        @Override
        public void onRow(GeneratedRow row) {
            long count = emitted.incrementAndGet();
            if ((count & 255) == 0) {
                long now = System.nanoTime();
                if (now - lastDrawNanos.get() > 80_000_000L) {
                    draw(false);
                }
            }
        }

        @Override
        public void onTableEnd(dev.sdg.core.schema.TableDef table, long rowsEmitted) {
            draw(emitted.get() >= total);
        }

        private void draw(boolean done) {
            long now = System.nanoTime();
            lastDrawNanos.set(now);
            long count = emitted.get();
            double pct = Math.min(1.0, (double) count / total);
            int width = 24;
            int filled = (int) Math.round(pct * width);
            String bar = "█".repeat(filled) + "░".repeat(Math.max(0, width - filled));
            double secs = Math.max(0.001, (now - startNanos) / 1_000_000_000.0);
            long rps = Math.round(count / secs);
            System.err.printf("\r  [%s] %3d%%  %,d / %,d rows  (%,d/s)  %-28s%s",
                    bar, Math.round(pct * 100), count, total, rps,
                    currentTable.length() > 28 ? currentTable.substring(0, 28) : currentTable,
                    done ? "\n" : "");
        }
    }

    public static SchemaModel loadSchema(
            Path projectFile,
            List<Path> ddlFiles,
            DialectType dialect,
            String jdbcUrl,
            String user,
            String password,
            List<String> schemas,
            Path driversDir
    ) throws Exception {
        return loadSchemaForDialect(projectFile, ddlFiles, dialect != null ? DialectId.from(dialect) : null,
                jdbcUrl, user, password, schemas, driversDir);
    }

    public static SchemaModel loadSchemaForDialect(
            Path projectFile,
            List<Path> ddlFiles,
            DialectId dialect,
            String jdbcUrl,
            String user,
            String password,
            List<String> schemas,
            Path driversDir
    ) throws Exception {
        if (driversDir != null) {
            DriverLoader.loadDriversFromDirectory(driversDir);
        }
        if (jdbcUrl != null && !jdbcUrl.isBlank()) {
            JdbcSecurityValidator.validateJdbcUrl(jdbcUrl);
            DialectId effective = (dialect != null) ? dialect : DialectRegistry.detectDialectIdFromJdbcUrl(jdbcUrl);
            try (Connection conn = DriverManager.getConnection(jdbcUrl, user, password)) {
                return new JdbcSchemaIntrospector().introspect(conn, effective, schemas);
            }
        }
        List<Path> resolvedDdls = new ArrayList<>();
        if (ddlFiles != null && !ddlFiles.isEmpty()) {
            resolvedDdls.addAll(ddlFiles);
        } else if (projectFile != null) {
            ProjectConfig cfg = new ProjectConfigLoader().load(projectFile);
            Path base = projectFile.toAbsolutePath().getParent();
            if (cfg.getDataSources() != null && !cfg.getDataSources().isEmpty()) {
                Map<String, SchemaModel> byDs = new LinkedHashMap<>();
                for (var ds : cfg.getDataSources()) {
                    List<Path> paths = ds.getDdlFiles().stream()
                            .map(rel -> base != null ? base.resolve(rel) : Path.of(rel))
                            .toList();
                    DialectId dsDialect = ds.getDialectId();
                    byDs.put(ds.getId(), paths.isEmpty()
                            ? new SchemaModel(dsDialect, List.of())
                            : SchemaInputDetector.parse(paths, dsDialect));
                }
                return SchemaModel.merge(cfg.getDialectId(), byDs);
            }
            for (String rel : cfg.getDdlFiles()) {
                resolvedDdls.add(base != null ? base.resolve(rel) : Path.of(rel));
            }
            if (dialect == null) dialect = cfg.getDialectId();
        }
        if (resolvedDdls.isEmpty()) {
            throw new IllegalArgumentException("Specify either --ddl, --project (with ddlFiles), or --jdbc-url");
        }
        return SchemaInputDetector.parse(resolvedDdls, dialect == null ? DialectId.GENERIC : dialect);
    }

    public static String resolveEnvOrDotEnv(String varName, Path projectDir) {
        return SecretResolver.lookupVar(varName, projectDir);
    }
}
