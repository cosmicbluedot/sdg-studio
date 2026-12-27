package dev.sdg.cli.cmd;

import dev.sdg.cli.CliContext;
import dev.sdg.cli.SdgCli;
import dev.sdg.cli.SecretResolver;
import dev.sdg.core.config.ChaosConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.config.ShardConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.generator.ExistingKeyProvider;
import dev.sdg.core.generator.QualityReport;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.generator.SyntheticDataGenerator;
import dev.sdg.core.parser.DriverLoader;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.security.JdbcSecurityValidator;
import dev.sdg.exporters.*;
import dev.sdg.exporters.WarehouseDdlGenerator.WarehouseOptions;
import dev.sdg.exporters.WarehouseDdlGenerator.WarehouseTarget;
import dev.sdg.exporters.parquet.ParquetExporter;
import org.apache.parquet.hadoop.metadata.CompressionCodecName;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.*;
import java.util.concurrent.Callable;

@Command(name = "generate", description = "Generate synthetic data to Direct DB, SQL, CSV, JSON, NDJSON, and/or Parquet.")
public final class GenerateCommand implements Callable<Integer> {

    @ParentCommand SdgCli parent;
    @Option(names = {"-p", "--project"}, required = true, description = "Path to sdg-project.yaml") Path projectFile;
    @Option(names = {"-d", "--ddl"}, description = "Override DDL file(s)") List<Path> ddlFiles;
    @Option(names = {"-f", "--format"}, split = ",", defaultValue = "SQL",
            description = "Export format(s): JDBC, SQL, CSV, JSON, NDJSON, PARQUET, DELTA, CDC_DEBEZIUM, DOCUMENT_NDJSON, ELASTICSEARCH_BULK")
    List<ExportFormat> formats;
    @Option(names = "--plugin-format", split = ",", description = "Custom RowSinkProvider plugin format ID(s)")
    List<String> pluginFormats;
    @Option(names = {"-o", "--output"}, defaultValue = "./output", description = "Output directory for file exports") Path outputDir;
    @Option(names = "--seed", description = "Override deterministic seed") Long seedOverride;
    @Option(names = "--workers", description = "Parallel worker threads for disjoint schema components (1 = single-threaded, 0 = auto)") Integer workers;
    @Option(names = "--shard-index", description = "Zero-based horizontal shard index (defaults to JOB_COMPLETION_INDEX env var or 0)") Integer shardIndex;
    @Option(names = "--shard-count", defaultValue = "1", description = "Total horizontal shards (>1 enables stateless sharding)") int shardCount;
    @Option(names = "--shard-mode", defaultValue = "COMPONENT", description = "Horizontal shard mode: COMPONENT, FACT_RANGE, ROOT_RANGE") ShardConfig.ShardMode shardMode;
    @Option(names = "--shard-root", description = "Root entity table for ROOT_RANGE sharding") String shardRoot;
    @Option(names = "--shard-phase", defaultValue = "ALL", description = "Sharding phase: ALL, REPLICATED, SHARDED") ShardConfig.ShardPhase shardPhase;
    @Option(names = "--jdbc-url", description = "Target JDBC URL (required for JDBC format or EXISTING_DB mode)") String jdbcUrl;
    @Option(names = "--user") String user;
    @Option(names = "--password", description = "DB password (or env:VAR)") String password;
    @Option(names = "--password-env", description = "Read DB password from environment variable") String passwordEnv;
    @Option(names = "--password-stdin", description = "Read DB password from stdin") boolean passwordStdin;
    @Option(names = "--schema", description = "Schema(s) when introspecting live DB") List<String> schemas;
    @Option(names = "--introspect-live", description = "Introspect schema from live JDBC URL instead of DDLs") boolean introspectLive;
    @Option(names = "--load-mode", defaultValue = "APPEND", description = "JDBC load mode: APPEND or CLEAN_AND_LOAD") JdbcBatchExporter.LoadMode loadMode;
    @Option(names = "--bulk-mode", defaultValue = "AUTO", description = "JDBC bulk loader mode: AUTO, NATIVE_ONLY, or JDBC_BATCH") BulkLoadMode bulkMode;
    @Option(names = "--allow-local-infile", defaultValue = "false", description = "Opt-in to MySQL in-memory LOAD DATA LOCAL INFILE streaming") boolean allowLocalInfile;
    @Option(names = "--bulk-scripts", defaultValue = "false", description = "Emit offline native bulk-loader scripts alongside CSV export") boolean generateBulkScripts;
    @Option(names = "--manifest-dir", defaultValue = "./runs", description = "Directory for JDBC rollback manifests") Path manifestDir;
    @Option(names = "--no-manifest", defaultValue = "false", description = "Skip per-row JDBC rollback manifest creation for high-volume bulk loads") boolean noManifest;
    @Option(names = "--parquet-compression", defaultValue = "UNCOMPRESSED",
            description = "Parquet compression codec: UNCOMPRESSED, SNAPPY, GZIP, ZSTD") CompressionCodecName parquetCompression;
    @Option(names = "--parquet-logical-types", defaultValue = "false",
            description = "Emit native Parquet DECIMAL/DATE/TIME/TIMESTAMP logical types for Snowflake/BigQuery/DuckDB/Spark") boolean parquetLogicalTypes;
    @Option(names = "--drivers-dir", description = "Directory containing external JDBC driver JARs") Path driversDir;
    @Option(names = "--allow-prod-override", description = "Explicitly allow writing to protected production host patterns") boolean allowProdOverride;
    @Option(names = "--report-json", description = "Path to write Quality Report JSON") Path reportJson;
    @Option(names = "--report-md", description = "Path to write Quality Report Markdown") Path reportMd;
    @Option(names = "--chaos-rate", description = "Override outer-loop chaos injection rate (0.0..0.5; >0 enables chaos)") Double chaosRate;
    @Option(names = "--chaos-mode", split = ",", description = "Comma-separated chaos modes (${COMPLETION-CANDIDATES})") List<ChaosConfig.ChaosMode> chaosModes;
    @Option(names = "--allow-constraint-violations", description = "Allow exporting chaos-mutated streams to JDBC sinks") boolean allowConstraintViolations;
    @Option(names = "--warehouse-ddl", split = ",", description = "Emit warehouse DDL/load scripts: SNOWFLAKE, BIGQUERY, DATABRICKS, REDSHIFT")
    List<WarehouseTarget> warehouseTargets;
    @Option(names = "--warehouse-stage", description = "Stage or bucket name for --warehouse-ddl") String warehouseStage;
    @Option(names = "--warehouse-uri-prefix", description = "Cloud URI prefix (e.g. s3://bucket/prefix or gs://bucket/prefix) for --warehouse-ddl")
    String warehouseUriPrefix;
    @Option(names = "--warehouse-iam-role", description = "IAM Role ARN for Redshift COPY --warehouse-ddl") String warehouseIamRole;

    @Override
    public Integer call() throws Exception {
        CliContext ctx = parent.ctx;
        ctx.ensurePluginsLoaded();
        if (driversDir != null) DriverLoader.loadDriversFromDirectory(driversDir);

        Path workspaceDir = projectFile.toAbsolutePath().getParent();
        String resolvedPass = SecretResolver.resolve(password, passwordEnv, passwordStdin, workspaceDir);

        ProjectConfigLoader loader = new ProjectConfigLoader();
        ProjectConfig cfg = loader.load(projectFile);
        if (seedOverride != null) cfg.setSeed(seedOverride);
        if (workers != null) cfg.setWorkers(workers);
        applyChaosOverrides(cfg);
        JdbcChaosGuard.assertSafeForJdbc(cfg.getChaos(), formats.contains(ExportFormat.JDBC));

        Path effectiveOutputDir = outputDir;
        if (shardCount > 1) {
            int resolvedShardIndex = resolveShardIndex(shardIndex);
            cfg.setSharding(new ShardConfig(resolvedShardIndex, shardCount, shardMode, shardRoot, shardPhase));
            if (formats.contains(ExportFormat.JDBC) && loadMode == JdbcBatchExporter.LoadMode.CLEAN_AND_LOAD) {
                throw new IllegalArgumentException(
                        "--load-mode CLEAN_AND_LOAD is forbidden when --shard-count > 1; truncate once before launching shards and use --load-mode APPEND.");
            }
            effectiveOutputDir = outputDir.resolve(String.format(Locale.ROOT, "shard-%04d", resolvedShardIndex));
        }

        SchemaModel schema = CliContext.loadSchemaForDialect(
                introspectLive ? null : projectFile,
                introspectLive ? null : ddlFiles,
                cfg.getDialectId(),
                introspectLive ? jdbcUrl : null,
                user, resolvedPass, schemas, null
        );

        GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);
        long expectedRows = plan.insertOrder().stream().mapToLong(TablePlan::targetRows).sum();
        List<RowSink> sinks = new ArrayList<>();
        Connection jdbcConn = null;
        JdbcBatchExporter jdbcExporter = null;
        ExistingKeyProvider keyProvider = ExistingKeyProvider.EMPTY;

        try {
            boolean needsJdbc = formats.contains(ExportFormat.JDBC);
            BulkLoadOptions bulkOpts = BulkLoadOptions.of(bulkMode, cfg.getChunkCommitSize(), false, allowLocalInfile);
            String effectiveJdbcUrl = jdbcUrl;
            if (needsJdbc || (jdbcUrl != null && !jdbcUrl.isBlank())) {
                if (jdbcUrl == null || jdbcUrl.isBlank()) {
                    throw new IllegalArgumentException("--jdbc-url is required when using format JDBC");
                }
                JdbcSecurityValidator.validateJdbcUrl(jdbcUrl);
                DialectId targetDialect = cfg.getDialectId() != null
                        ? cfg.getDialectId() : DialectRegistry.detectDialectIdFromJdbcUrl(jdbcUrl);
                effectiveJdbcUrl = BulkLoadOptions.optimizeJdbcUrlForDialect(jdbcUrl, targetDialect, bulkOpts);
                jdbcConn = DriverManager.getConnection(effectiveJdbcUrl, user, resolvedPass);
                keyProvider = new JdbcExistingKeyProvider(jdbcConn, targetDialect.toLegacyTypeOrGeneric());
            }

            if (needsJdbc) {
                jdbcExporter = new JdbcBatchExporter(
                        jdbcConn, effectiveJdbcUrl, cfg, cfg.getDialectId(), plan, loadMode, allowProdOverride,
                        noManifest ? null : manifestDir, null, false, null);
                jdbcExporter.setBulkLoadOptions(bulkOpts);
                sinks.add(jdbcExporter);
            }
            ParquetExporter.ParquetTypeMode pTypeMode = parquetLogicalTypes
                    ? ParquetExporter.ParquetTypeMode.NATIVE_LOGICAL
                    : ParquetExporter.ParquetTypeMode.STRING_COMPAT;
            ExportSinkFactory.addNonJdbcSinks(
                    sinks, formats, pluginFormats, effectiveOutputDir, cfg.getDialectId(),
                    schema, cfg, parquetCompression, pTypeMode);
            RowSink progress = ctx.progressSink(expectedRows);
            if (progress != null) sinks.add(progress);

            QualityReport report;
            try (CompositeRowSink composite = new CompositeRowSink(sinks)) {
                report = new SyntheticDataGenerator().generate(schema, cfg, composite, workspaceDir, keyProvider);
            }

            if (shardCount > 1) {
                Files.createDirectories(effectiveOutputDir);
                writeReport(effectiveOutputDir.resolve("quality-report.json"), report.toJson());
            }
            if (generateBulkScripts && formats.contains(ExportFormat.CSV)) {
                List<Path> scripts = BulkLoadScriptGenerator.writeScriptsWithIds(
                        effectiveOutputDir.resolve("bulk-loaders"), effectiveOutputDir.resolve("csv"),
                        plan, cfg.getDialectId(), schema.dataSourceDialectIds(), null);
                ctx.info(String.format("Wrote %d offline bulk-loader script(s) to %s",
                        scripts.size(), effectiveOutputDir.resolve("bulk-loaders")));
            }
            if (warehouseTargets != null && !warehouseTargets.isEmpty()) {
                List<TableDef> tables = plan.insertOrder().stream()
                        .filter(tp -> tp.mode() != TableMode.SKIP && tp.mode() != TableMode.EXISTING_DB)
                        .map(TablePlan::table).toList();
                Path ddlDir = effectiveOutputDir.resolve("warehouse-ddl");
                for (WarehouseTarget target : warehouseTargets) {
                    WarehouseOptions wOpts = new WarehouseOptions(
                            target, null, null, warehouseStage, warehouseUriPrefix, warehouseIamRole, false);
                    WarehouseDdlGenerator.writeScript(ddlDir, tables, wOpts);
                }
                ctx.info(String.format("Wrote %d warehouse DDL script(s) to %s", warehouseTargets.size(), ddlDir));
            }
            if (jdbcExporter != null) {
                ctx.printBulkLoadSummary(jdbcExporter.bulkLoadReport());
            }
            if (reportJson != null) writeReport(reportJson, report.toJson());
            if (reportMd != null) writeReport(reportMd, report.toMarkdown());

            if (ctx.json) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("rowsGenerated", report.totalRowsGenerated());
                out.put("durationMs", report.durationMs());
                out.put("rowsPerSecond", Math.round(report.rowsPerSecond()));
                out.put("seed", report.seed());
                out.put("allAssertionsPassed", report.allAssertionsPassed());
                if (jdbcExporter != null && jdbcExporter.manifestPath() != null) {
                    out.put("manifestPath", jdbcExporter.manifestPath().toString());
                }
                if (jdbcExporter != null) out.put("bulkLoadReport", jdbcExporter.bulkLoadReport());
                ctx.printJson(out);
            } else {
                ctx.info(String.format("%s %d rows in %d ms (%.0f rows/sec, seed=%d)",
                        ctx.okTag("Generated"), report.totalRowsGenerated(), report.durationMs(),
                        report.rowsPerSecond(), report.seed()));
                if (jdbcExporter != null && jdbcExporter.manifestPath() != null) {
                    ctx.info("Rollback manifest: " + jdbcExporter.manifestPath());
                }
                if (report.chaosManifest() != null && report.chaosManifest().enabled()) {
                    ctx.info(String.format("Chaos injected: %d fault(s) across %d rows (modes=%s)",
                            report.chaosManifest().totalInjections(),
                            report.chaosManifest().totalRowsObserved(),
                            report.chaosManifest().countsByMode()));
                }
                if (!report.allAssertionsPassed()) {
                    ctx.error(ctx.errTag("Quality-gate assertions FAILED:"));
                    for (QualityReport.AssertionResult ar : report.assertions()) {
                        if (!ar.passed()) {
                            ctx.error(String.format("  - [FAIL] %s (%s): %s", ar.name(), ar.table(), ar.details()));
                        }
                    }
                }
            }
            return report.allAssertionsPassed() ? 0 : 2;
        } finally {
            if (jdbcConn != null) jdbcConn.close();
        }
    }

    private void applyChaosOverrides(ProjectConfig cfg) {
        if (chaosRate == null && (chaosModes == null || chaosModes.isEmpty()) && !allowConstraintViolations) {
            return;
        }
        ChaosConfig chaos = cfg.getChaos() != null ? cfg.getChaos() : new ChaosConfig();
        if (chaosRate != null) {
            chaos.setRate(chaosRate);
            chaos.setEnabled(chaosRate > 0.0);
        } else if (chaosModes != null && !chaosModes.isEmpty()) {
            chaos.setEnabled(true);
        }
        if (chaosModes != null && !chaosModes.isEmpty()) {
            chaos.setModes(chaosModes);
        }
        if (allowConstraintViolations) {
            chaos.setAllowConstraintViolations(true);
        }
        cfg.setChaos(chaos);
    }

    private static int resolveShardIndex(Integer explicitIndex) {
        if (explicitIndex != null) return explicitIndex;
        String env = System.getenv("JOB_COMPLETION_INDEX");
        if (env != null && !env.isBlank()) {
            return Integer.parseInt(env.trim());
        }
        return 0;
    }

    private static void writeReport(Path path, String content) throws IOException {
        Path parentDir = path.getParent();
        if (parentDir != null) Files.createDirectories(parentDir);
        Files.writeString(path, content);
    }
}
