package dev.sdg.cli;

import dev.sdg.core.config.FpeColumnConfig;
import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.config.SubsetConfig;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.generator.ExistingKeyProvider;
import dev.sdg.core.generator.QualityReport;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.generator.SyntheticDataGenerator;
import dev.sdg.core.parser.DatabaseProfiler;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.parser.DriverLoader;
import dev.sdg.core.parser.JdbcSchemaIntrospector;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.profiler.CsvProfileExtractor;
import dev.sdg.core.profiler.ProfileApplier;
import dev.sdg.core.profiler.StatisticalProfile;
import dev.sdg.core.profiler.ZeroPiiJdbcProfiler;
import dev.sdg.core.schema.SchemaDiff;
import dev.sdg.core.schema.SchemaDriftAnalyzer;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.security.JdbcSecurityValidator;
import dev.sdg.exporters.*;
import dev.sdg.exporters.parquet.ParquetExporter;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.*;
import java.util.concurrent.Callable;

/**
 * Picocli entry point for the Synthetic Data Generator CLI (local terminal &amp; CI/CD pipelines).
 */
@Command(
        name = "sdg",
        mixinStandardHelpOptions = true,
        version = "sdg 0.1.0",
        description = "Constraint-aware synthetic data generator for enterprise relational databases.",
        subcommands = {
                SdgCli.InspectCommand.class,
                SdgCli.ValidateCommand.class,
                SdgCli.DiffCommand.class,
                SdgCli.PlanCommand.class,
                SdgCli.ProfileCommand.class,
                SdgCli.ApplyProfileCommand.class,
                SdgCli.GenerateCommand.class,
                SdgCli.CopyMaskCommand.class,
                SdgCli.RollbackCommand.class
        }
)
public final class SdgCli implements Runnable {

    public static void main(String[] args) {
        int exitCode = new CommandLine(new SdgCli()).execute(args);
        System.exit(exitCode);
    }

    @Override
    public void run() {
        CommandLine.usage(this, System.out);
    }

    static SchemaModel loadSchema(
            Path projectFile,
            List<Path> ddlFiles,
            DialectType dialect,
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
            DialectType effective = (dialect != null) ? dialect : DialectRegistry.detectFromJdbcUrl(jdbcUrl);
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
                DdlSchemaParser ddlParser = new DdlSchemaParser();
                for (var ds : cfg.getDataSources()) {
                    List<Path> paths = ds.getDdlFiles().stream().map(base::resolve).toList();
                    byDs.put(ds.getId(), paths.isEmpty()
                            ? new SchemaModel(ds.getDialect(), List.of())
                            : ddlParser.parseFiles(paths, ds.getDialect()));
                }
                return SchemaModel.merge(cfg.getDialect(), byDs);
            }
            for (String rel : cfg.getDdlFiles()) {
                resolvedDdls.add(base.resolve(rel));
            }
            if (dialect == null) dialect = cfg.getDialect();
        }
        if (resolvedDdls.isEmpty()) {
            throw new IllegalArgumentException("Specify either --ddl, --project (with ddlFiles), or --jdbc-url");
        }
        return new DdlSchemaParser().parseFiles(resolvedDdls, dialect == null ? DialectType.GENERIC : dialect);
    }

    @Command(name = "inspect", description = "Inspect DDL files or a live DB schema and summarize tables & constraints.")
    static final class InspectCommand implements Callable<Integer> {
        @Option(names = {"-p", "--project"}, description = "Path to sdg-project.yaml") Path projectFile;
        @Option(names = {"-d", "--ddl"}, description = "DDL file(s) to parse") List<Path> ddlFiles;
        @Option(names = "--dialect", description = "SQL dialect (${COMPLETION-CANDIDATES})") DialectType dialect;
        @Option(names = "--jdbc-url", description = "Live JDBC URL to introspect") String jdbcUrl;
        @Option(names = "--user", description = "DB username") String user;
        @Option(names = "--password", description = "DB password") String password;
        @Option(names = "--schema", description = "Schema filter(s) for live introspection") List<String> schemas;
        @Option(names = "--drivers-dir", description = "Directory with external JDBC JARs") Path driversDir;

        @Override
        public Integer call() throws Exception {
            SchemaModel schema = loadSchema(projectFile, ddlFiles, dialect, jdbcUrl, user, password, schemas, driversDir);
            System.out.printf("Schema (%s): %d tables%n", schema.dialect(), schema.tableCount());
            for (TableDef t : schema.allTables()) {
                System.out.printf("  - %s (%d cols, PK=%s, FKs=%d, Checks=%d)%n",
                        t.id().qualifiedName(), t.columns().size(), t.primaryKeyColumns(),
                        t.foreignKeys().size(), t.checkConstraints().size());
            }
            return 0;
        }
    }

    @Command(name = "validate", description = "Validate sdg-project.yaml rules against DDL or live DB schema (CI/CD gate).")
    static final class ValidateCommand implements Callable<Integer> {
        @Option(names = {"-p", "--project"}, required = true, description = "Path to sdg-project.yaml") Path projectFile;
        @Option(names = {"-d", "--ddl"}, description = "Override DDL file(s)") List<Path> ddlFiles;
        @Option(names = "--jdbc-url", description = "Validate against live JDBC DB instead of DDLs") String jdbcUrl;
        @Option(names = "--user") String user;
        @Option(names = "--password") String password;
        @Option(names = "--schema") List<String> schemas;
        @Option(names = "--drivers-dir") Path driversDir;
        @Option(names = "--strict", description = "Also fail (exit 1) when advisory WARNINGs are present") boolean strict;

        @Override
        public Integer call() throws Exception {
            ProjectConfigLoader loader = new ProjectConfigLoader();
            ProjectConfig cfg = loader.load(projectFile);
            SchemaModel schema = loadSchema(projectFile, ddlFiles, cfg.getDialect(), jdbcUrl, user, password, schemas, driversDir);
            List<dev.sdg.core.config.ValidationIssue> detailed = loader.validateDetailed(schema, cfg);
            List<dev.sdg.core.config.ValidationIssue> errors = detailed.stream()
                    .filter(i -> i.severity() == dev.sdg.core.config.ValidationIssue.Severity.ERROR).toList();
            List<dev.sdg.core.config.ValidationIssue> warnings = detailed.stream()
                    .filter(i -> i.severity() == dev.sdg.core.config.ValidationIssue.Severity.WARNING).toList();
            if (detailed.isEmpty()) {
                System.out.println("VALID: No configuration issues found (" + schema.tableCount() + " tables).");
                return 0;
            }
            for (var e : errors) {
                System.err.println("  [ERROR] " + e.message());
            }
            for (var w : warnings) {
                System.out.println("  [WARN]  " + w.message()
                        + (w.precedenceNote() != null ? " — " + w.precedenceNote() : ""));
            }
            if (!errors.isEmpty() || (strict && !warnings.isEmpty())) {
                System.err.printf("INVALID: %d error(s), %d warning(s).%n", errors.size(), warnings.size());
                return 1;
            }
            System.out.printf("VALID WITH WARNINGS: 0 error(s), %d warning(s) (%d tables).%n",
                    warnings.size(), schema.tableCount());
            return 0;
        }
    }

    @Command(name = "diff", aliases = "drift", description = "Compare baseline DDL against an updated DDL or live DB for schema drift and rule impact.")
    static final class DiffCommand implements Callable<Integer> {
        @Option(names = "--baseline", required = true, description = "Baseline DDL file(s)") List<Path> baselineDdls;
        @Option(names = "--current", description = "Updated DDL file(s)") List<Path> currentDdls;
        @Option(names = {"-p", "--project"}, description = "Optional sdg-project.yaml to list impacted rules") Path projectFile;
        @Option(names = "--dialect", defaultValue = "GENERIC") DialectType dialect;
        @Option(names = "--jdbc-url", description = "Compare baseline DDL against live DB") String jdbcUrl;
        @Option(names = "--user") String user;
        @Option(names = "--password") String password;
        @Option(names = "--schema") List<String> schemas;
        @Option(names = "--drivers-dir") Path driversDir;
        @Option(names = "--fail-on-breaking", description = "Exit with code 2 if breaking drift is detected") boolean failOnBreaking;

        @Override
        public Integer call() throws Exception {
            DdlSchemaParser parser = new DdlSchemaParser();
            SchemaModel base = parser.parseFiles(baselineDdls, dialect);
            SchemaModel cur = loadSchema(null, currentDdls, dialect, jdbcUrl, user, password, schemas, driversDir);
            SchemaDiff diff = SchemaDiff.compare(base, cur);

            if (!diff.hasChanges()) {
                System.out.println("No schema drift detected.");
                return 0;
            }
            System.out.println("Added tables: " + diff.addedTables());
            System.out.println("Removed tables: " + diff.removedTables());
            for (SchemaDiff.ColumnChange cc : diff.columnChanges()) {
                System.out.printf("  [%s%s] %s.%s: %s%n",
                        cc.breaking() ? "BREAKING:" : "", cc.kind(), cc.tableId(), cc.columnName(), cc.details());
            }
            for (SchemaDiff.ConstraintChange cc : diff.constraintChanges()) {
                System.out.printf("  [%s%s] %s (%s): %s%n",
                        cc.breaking() ? "BREAKING:" : "", cc.kind(), cc.tableId(), cc.name(), cc.details());
            }
            if (projectFile != null && Files.exists(projectFile)) {
                ProjectConfig cfg = new ProjectConfigLoader().load(projectFile);
                List<SchemaDriftAnalyzer.ImpactedRule> impacts = SchemaDriftAnalyzer.analyzeImpact(cur, diff, cfg);
                if (!impacts.isEmpty()) {
                    System.out.println("Impacted project rules (" + impacts.size() + "):");
                    for (var imp : impacts) {
                        System.out.printf("  [%s] %s (%s): %s%n", imp.severity(), imp.table(), imp.ruleKind(), imp.reason());
                    }
                }
            }
            return (failOnBreaking && diff.hasBreakingChanges()) ? 2 : 0;
        }
    }

    @Command(name = "plan", description = "Display topological insert order, delete order, and deferred cycle updates.")
    static final class PlanCommand implements Callable<Integer> {
        @Option(names = {"-p", "--project"}, required = true) Path projectFile;
        @Option(names = {"-d", "--ddl"}) List<Path> ddlFiles;

        @Override
        public Integer call() throws Exception {
            ProjectConfig cfg = new ProjectConfigLoader().load(projectFile);
            SchemaModel schema = loadSchema(projectFile, ddlFiles, cfg.getDialect(), null, null, null, null, null);
            GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);
            System.out.println("Insert order:");
            int idx = 1;
            for (TablePlan tp : plan.insertOrder()) {
                System.out.printf("  %d. %s [mode=%s, targetRows=%d, activeFKs=%d, selfFKs=%d, deferredFKs=%d]%n",
                        idx++, tp.table().id().qualifiedName(), tp.mode(), tp.targetRows(),
                        tp.activeForeignKeys().size(), tp.selfReferencingForeignKeys().size(), tp.deferredForeignKeys().size());
            }
            System.out.println("Delete order: " + plan.deleteOrder());
            return 0;
        }
    }

    @Command(name = "profile", description = "Run zero-PII statistical profiling from a live DB or CSVs (for air-gapped profile.json or sdg-project.yaml).")
    static final class ProfileCommand implements Callable<Integer> {
        @Option(names = "--jdbc-url", description = "Live JDBC URL to profile (read-only bounded scan)") String jdbcUrl;
        @Option(names = "--user") String user;
        @Option(names = "--password") String password;
        @Option(names = "--dialect") DialectType dialect;
        @Option(names = "--schema", description = "Schema filter(s) for JDBC") List<String> schemas;
        @Option(names = "--table", description = "Optional table filter(s) for JDBC") List<String> tables;
        @Option(names = "--drivers-dir") Path driversDir;
        @Option(names = "--csv", description = "CSV file(s) to profile: table=path.csv or path.csv (repeatable)") List<String> csvSpecs;
        @Option(names = {"-d", "--ddl"}, description = "Optional DDL file(s) for CSV column types and constraints") List<Path> ddlFiles;
        @Option(names = {"-o", "--output"}, description = "Output path (writes profile.json if ending in .json, else updates sdg-project.yaml)") Path outputPath;
        @Option(names = "--out-profile", description = "Write portable zero-PII profile.json artifact (air-gapped workflow)") Path outProfilePath;
        @Option(names = "--epsilon", description = "Enable differential privacy with given epsilon budget (e.g. 2.0)") Double epsilon;
        @Option(names = "--k-anonymity", defaultValue = "5", description = "Suppress category buckets below k rows (default 5)") int kAnonymity;
        @Option(names = "--max-rows", defaultValue = "5000", description = "Max sampled rows per table (default 5000, max 25000)") int maxRows;
        @Option(names = "--seed", defaultValue = "42", description = "Deterministic sampling/DP seed") long seed;
        @Option(names = "--overwrite", description = "Overwrite existing custom column rules when writing YAML") boolean overwrite;
        @Option(names = "--no-pii", description = "Skip auto-binding Faker/Pattern rules to detected PII columns") boolean noPii;
        @Option(names = "--apply-masking", description = "Also populate Copy-and-Mask policy for detected PII columns") boolean applyMasking;

        @Override
        public Integer call() throws Exception {
            boolean hasJdbc = jdbcUrl != null && !jdbcUrl.isBlank();
            boolean hasCsv = csvSpecs != null && !csvSpecs.isEmpty();
            if (!hasJdbc && !hasCsv) {
                throw new IllegalArgumentException("Specify either --jdbc-url or one or more --csv inputs.");
            }
            if (outputPath == null && outProfilePath == null) {
                throw new IllegalArgumentException("Specify --out-profile <profile.json> and/or -o <sdg-project.yaml>.");
            }
            boolean outputIsJson = outputPath != null && outputPath.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".json");
            Path jsonTarget = outProfilePath != null ? outProfilePath : (outputIsJson ? outputPath : null);
            Path yamlTarget = (outputPath != null && !outputIsJson) ? outputPath : null;

            StatisticalProfile.PrivacySettings privacy = new StatisticalProfile.PrivacySettings(
                    epsilon != null && epsilon > 0.0, epsilon, kAnonymity, 25, maxRows, true, seed
            );

            StatisticalProfile profile;
            SchemaModel schema = null;
            DialectType effectiveDialect = dialect;
            if (hasJdbc) {
                if (driversDir != null) DriverLoader.loadDriversFromDirectory(driversDir);
                JdbcSecurityValidator.validateJdbcUrl(jdbcUrl);
                effectiveDialect = dialect != null ? dialect : DialectRegistry.detectFromJdbcUrl(jdbcUrl);
                try (Connection conn = DriverManager.getConnection(jdbcUrl, user, password)) {
                    schema = new JdbcSchemaIntrospector().introspect(conn, effectiveDialect, schemas, tables);
                    profile = new ZeroPiiJdbcProfiler().profileSchema(conn, schema, privacy);
                }
            } else {
                if (ddlFiles != null && !ddlFiles.isEmpty()) {
                    schema = new DdlSchemaParser().parseFiles(ddlFiles, effectiveDialect != null ? effectiveDialect : DialectType.GENERIC);
                }
                Map<String, Path> csvMap = new LinkedHashMap<>();
                for (String spec : csvSpecs) {
                    int eq = spec.indexOf('=');
                    if (eq > 0 && eq < spec.length() - 1) {
                        csvMap.put(spec.substring(0, eq).trim(), Path.of(spec.substring(eq + 1).trim()));
                    } else {
                        Path p = Path.of(spec.trim());
                        csvMap.put(CsvProfileExtractor.stripCsvExtension(p.getFileName().toString()), p);
                    }
                }
                profile = new CsvProfileExtractor().profileFiles(csvMap, schema, privacy);
            }

            if (jsonTarget != null) {
                if (jsonTarget.getParent() != null) Files.createDirectories(jsonTarget.getParent());
                Files.writeString(jsonTarget, profile.toJson());
                System.out.printf("Wrote zero-PII profile (%d table(s), %d PII finding(s)) to: %s%n",
                        profile.tables().size(), profile.piiFindings().size(), jsonTarget);
            }
            if (yamlTarget != null) {
                ProjectConfigLoader loader = new ProjectConfigLoader();
                ProjectConfig cfg = Files.exists(yamlTarget) ? loader.load(yamlTarget) : new ProjectConfig();
                if (effectiveDialect != null) cfg.setDialect(effectiveDialect);
                ProfileApplier.ApplyOptions opts = new ProfileApplier.ApplyOptions(
                        true, true, true, true, true, true, true, true, true,
                        !noPii, applyMasking, overwrite
                );
                ProfileApplier.ApplyProfileResult applied = ProfileApplier.apply(cfg, schema, profile, opts);
                loader.save(applied.updatedConfig(), yamlTarget);
                System.out.println("Saved profiled workspace configuration to: " + yamlTarget
                        + " " + applied.countsByKind());
            }
            return 0;
        }
    }

    @Command(name = "apply-profile", description = "Apply an air-gapped zero-PII profile.json onto sdg-project.yaml.")
    static final class ApplyProfileCommand implements Callable<Integer> {
        @Option(names = {"-p", "--project"}, required = true, description = "Path to sdg-project.yaml") Path projectFile;
        @Option(names = "--profile", required = true, description = "Path to zero-PII profile.json") Path profileFile;
        @Option(names = {"-d", "--ddl"}, description = "Override DDL file(s)") List<Path> ddlFiles;
        @Option(names = {"-o", "--output"}, description = "Output YAML path (defaults to updating --project in place)") Path outputYaml;
        @Option(names = "--overwrite", description = "Overwrite existing custom column rules") boolean overwrite;
        @Option(names = "--no-pii", description = "Skip auto-binding Faker/Pattern rules to detected PII columns") boolean noPii;
        @Option(names = "--apply-masking", description = "Also populate Copy-and-Mask policy for detected PII columns") boolean applyMasking;

        @Override
        public Integer call() throws Exception {
            ProjectConfigLoader loader = new ProjectConfigLoader();
            ProjectConfig cfg = loader.load(projectFile);
            SchemaModel schema = loadSchema(projectFile, ddlFiles, cfg.getDialect(), null, null, null, null, null);
            StatisticalProfile profile = StatisticalProfile.fromJson(Files.readString(profileFile));
            ProfileApplier.ApplyOptions opts = new ProfileApplier.ApplyOptions(
                    true, true, true, true, true, true, true, true, true,
                    !noPii, applyMasking, overwrite
            );
            ProfileApplier.ApplyProfileResult res = ProfileApplier.apply(cfg, schema, profile, opts);
            Path target = outputYaml != null ? outputYaml : projectFile;
            loader.save(res.updatedConfig(), target);
            System.out.println("Applied profile.json to " + target + ": " + res.countsByKind());
            long errors = res.remainingIssues().stream()
                    .filter(i -> i.severity() == dev.sdg.core.config.ValidationIssue.Severity.ERROR).count();
            if (errors > 0) {
                System.err.println("Note: " + errors + " validation error(s) remain — run `sdg validate` for details.");
            }
            return 0;
        }
    }

    @Command(name = "generate", description = "Generate synthetic data to Direct DB, SQL, CSV, JSON, NDJSON, and/or Parquet.")
    static final class GenerateCommand implements Callable<Integer> {
        @Option(names = {"-p", "--project"}, required = true, description = "Path to sdg-project.yaml") Path projectFile;
        @Option(names = {"-d", "--ddl"}, description = "Override DDL file(s)") List<Path> ddlFiles;
        @Option(names = {"-f", "--format"}, split = ",", defaultValue = "SQL",
                description = "Export format(s): JDBC, SQL, CSV, JSON, NDJSON, PARQUET") List<ExportFormat> formats;
        @Option(names = {"-o", "--output"}, defaultValue = "./output", description = "Output directory for file exports") Path outputDir;
        @Option(names = "--seed", description = "Override deterministic seed") Long seedOverride;
        @Option(names = "--jdbc-url", description = "Target JDBC URL (required for JDBC format or EXISTING_DB mode)") String jdbcUrl;
        @Option(names = "--user") String user;
        @Option(names = "--password") String password;
        @Option(names = "--schema", description = "Schema(s) when introspecting live DB") List<String> schemas;
        @Option(names = "--introspect-live", description = "Introspect schema from live JDBC URL instead of DDLs") boolean introspectLive;
        @Option(names = "--load-mode", defaultValue = "APPEND", description = "JDBC load mode: APPEND or CLEAN_AND_LOAD") JdbcBatchExporter.LoadMode loadMode;
        @Option(names = "--bulk-mode", defaultValue = "AUTO", description = "JDBC bulk loader mode: AUTO, NATIVE_ONLY, or JDBC_BATCH") BulkLoadMode bulkMode;
        @Option(names = "--allow-local-infile", defaultValue = "false", description = "Opt-in to MySQL in-memory LOAD DATA LOCAL INFILE streaming") boolean allowLocalInfile;
        @Option(names = "--bulk-scripts", defaultValue = "false", description = "Emit offline native bulk-loader scripts alongside CSV export") boolean generateBulkScripts;
        @Option(names = "--manifest-dir", defaultValue = "./runs", description = "Directory for JDBC rollback manifests") Path manifestDir;
        @Option(names = "--drivers-dir", description = "Directory containing external JDBC driver JARs") Path driversDir;
        @Option(names = "--allow-prod-override", description = "Explicitly allow writing to protected production host patterns") boolean allowProdOverride;
        @Option(names = "--report-json", description = "Path to write Quality Report JSON") Path reportJson;
        @Option(names = "--report-md", description = "Path to write Quality Report Markdown") Path reportMd;

        @Override
        public Integer call() throws Exception {
            if (driversDir != null) DriverLoader.loadDriversFromDirectory(driversDir);

            ProjectConfigLoader loader = new ProjectConfigLoader();
            ProjectConfig cfg = loader.load(projectFile);
            if (seedOverride != null) cfg.setSeed(seedOverride);

            Path workspaceDir = projectFile.toAbsolutePath().getParent();
            SchemaModel schema = loadSchema(
                    introspectLive ? null : projectFile,
                    introspectLive ? null : ddlFiles,
                    cfg.getDialect(),
                    introspectLive ? jdbcUrl : null,
                    user, password, schemas, null
            );

            GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);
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
                    DialectType targetDialect = cfg.getDialect() != null
                            ? cfg.getDialect() : DialectRegistry.detectFromJdbcUrl(jdbcUrl);
                    effectiveJdbcUrl = BulkLoadOptions.optimizeJdbcUrl(jdbcUrl, targetDialect, bulkOpts);
                    jdbcConn = DriverManager.getConnection(effectiveJdbcUrl, user, password);
                    keyProvider = new JdbcExistingKeyProvider(jdbcConn, targetDialect);
                }

                for (ExportFormat fmt : formats) {
                    switch (fmt) {
                        case JDBC -> {
                            jdbcExporter = new JdbcBatchExporter(
                                    jdbcConn, effectiveJdbcUrl, cfg, plan, loadMode, allowProdOverride, manifestDir);
                            jdbcExporter.setBulkLoadOptions(bulkOpts);
                            sinks.add(jdbcExporter);
                        }
                        case SQL -> sinks.add(new SqlScriptExporter(
                                outputDir.resolve("sql"),
                                cfg.getDialect(),
                                schema.dataSourceDialects(),
                                true,
                                cfg.getChunkCommitSize()));
                        case CSV -> sinks.add(new CsvExporter(outputDir.resolve("csv")));
                        case JSON -> sinks.add(new JsonExporter(outputDir.resolve("json"), false));
                        case NDJSON -> sinks.add(new JsonExporter(outputDir.resolve("ndjson"), true));
                        case PARQUET -> sinks.add(new ParquetExporter(outputDir.resolve("parquet")));
                    }
                }

                QualityReport report;
                try (CompositeRowSink composite = new CompositeRowSink(sinks)) {
                    report = new SyntheticDataGenerator().generate(schema, cfg, composite, workspaceDir, keyProvider);
                }

                if (generateBulkScripts && formats.contains(ExportFormat.CSV)) {
                    List<Path> scripts = BulkLoadScriptGenerator.writeScripts(
                            outputDir.resolve("bulk-loaders"), outputDir.resolve("csv"),
                            plan, cfg.getDialect(), schema.dataSourceDialects(), null);
                    System.out.printf("Wrote %d offline bulk-loader script(s) to %s%n",
                            scripts.size(), outputDir.resolve("bulk-loaders"));
                }
                if (jdbcExporter != null) {
                    printBulkLoadSummary(jdbcExporter.bulkLoadReport());
                }
                if (reportJson != null) {
                    writeReport(reportJson, report.toJson());
                }
                if (reportMd != null) {
                    writeReport(reportMd, report.toMarkdown());
                }

                System.out.printf("Generated %d rows in %d ms (%.0f rows/sec, seed=%d)%n",
                        report.totalRowsGenerated(), report.durationMs(), report.rowsPerSecond(), report.seed());
                if (jdbcExporter != null && jdbcExporter.manifestPath() != null) {
                    System.out.println("Rollback manifest: " + jdbcExporter.manifestPath());
                }
                if (!report.allAssertionsPassed()) {
                    System.err.println("Quality-gate assertions FAILED:");
                    for (QualityReport.AssertionResult ar : report.assertions()) {
                        if (!ar.passed()) {
                            System.err.printf("  - [FAIL] %s (%s): %s%n", ar.name(), ar.table(), ar.details());
                        }
                    }
                    return 2;
                }
                return 0;
            } finally {
                if (jdbcConn != null) jdbcConn.close();
            }
        }

        private void writeReport(Path path, String content) throws IOException {
            if (path.getParent() != null) Files.createDirectories(path.getParent());
            Files.writeString(path, content);
        }
    }

    @Command(name = "rollback", description = "Surgically delete rows inserted by a previous JDBC run using its Run Manifest.")
    static final class RollbackCommand implements Callable<Integer> {
        @Option(names = "--manifest", required = true, description = "Path to *.manifest.jsonl.gz") Path manifestPath;
        @Option(names = "--jdbc-url", required = true) String jdbcUrl;
        @Option(names = "--user") String user;
        @Option(names = "--password") String password;
        @Option(names = "--chunk-size", defaultValue = "2000") int chunkSize;
        @Option(names = "--drivers-dir") Path driversDir;

        @Override
        public Integer call() throws Exception {
            if (driversDir != null) DriverLoader.loadDriversFromDirectory(driversDir);
            JdbcSecurityValidator.validateJdbcUrl(jdbcUrl);
            try (Connection conn = DriverManager.getConnection(jdbcUrl, user, password)) {
                JdbcRunRollback.RollbackResult result = new JdbcRunRollback().rollback(conn, manifestPath, chunkSize);
                System.out.printf("Rolled back run %s: deleted %d rows %s%n",
                        result.runId(), result.totalDeleted(), result.deletedByTable());
            }
            return 0;
        }
    }

    @Command(name = "copy-mask", description = "Copy data from a Source DB, deterministically mask PII columns, and write to a Target DB and/or files.")
    static final class CopyMaskCommand implements Callable<Integer> {
        @Option(names = {"-p", "--project"}, required = true, description = "Path to sdg-project.yaml") Path projectFile;
        @Option(names = "--source-url", required = true, description = "Read-only source JDBC URL") String sourceUrl;
        @Option(names = "--source-user") String sourceUser;
        @Option(names = "--source-password") String sourcePassword;
        @Option(names = "--source-ds", description = "Optional datasource ID filter for multi-DB workspaces") String sourceDataSourceId;
        @Option(names = "--target-url", description = "Target Dev/QA JDBC URL (when -f includes JDBC)") String targetUrl;
        @Option(names = "--target-user") String targetUser;
        @Option(names = "--target-password") String targetPassword;
        @Option(names = "--load-mode", defaultValue = "APPEND") JdbcBatchExporter.LoadMode loadMode;
        @Option(names = "--bulk-mode", defaultValue = "AUTO", description = "JDBC bulk loader mode: AUTO, NATIVE_ONLY, or JDBC_BATCH") BulkLoadMode bulkMode;
        @Option(names = "--allow-local-infile", defaultValue = "false", description = "Opt-in to MySQL in-memory LOAD DATA LOCAL INFILE streaming") boolean allowLocalInfile;
        @Option(names = "--bulk-scripts", defaultValue = "false", description = "Emit offline native bulk-loader scripts alongside CSV export") boolean generateBulkScripts;
        @Option(names = "--fk-mode", description = "FK_COHERENT | DISABLE_TARGET_FKS | IGNORE_FKS") MaskingConfig.FkHandlingMode fkMode;
        @Option(names = "--revalidate-fks", defaultValue = "false") boolean revalidateFks;
        @Option(names = "--preserve-ids", defaultValue = "true") boolean preserveIds;
        @Option(names = "--allow-prod-override", defaultValue = "false") boolean allowProdOverride;
        @Option(names = "--allow-same-db", defaultValue = "false") boolean allowSameDb;
        @Option(names = {"-f", "--format"}, split = ",", defaultValue = "SQL") List<ExportFormat> formats;
        @Option(names = {"-o", "--output"}, defaultValue = "./output/copy-mask") Path outputDir;
        @Option(names = "--seed") Long seedOverride;
        @Option(names = "--mask-secret") String maskSecret;
        @Option(names = "--max-rows", description = "Max rows per table (0 = all rows)") Integer maxRows;
        @Option(names = "--batch-size", description = "JDBC batch commit size (default 2000)") Integer batchSize;
        @Option(names = "--parallelism", description = "Concurrent table workers (1..8)") Integer parallelism;
        @Option(names = "--tables", split = ",") List<String> tables;
        @Option(names = "--anchor-table", description = "Smart relational subset anchor table") String anchorTable;
        @Option(names = "--subset-mode", description = "PERCENT | ROW_COUNT | WHERE_ONLY") SubsetConfig.SampleMode subsetMode;
        @Option(names = "--subset-percent", description = "Percentage of anchor rows (0.01..100)") Double subsetPercent;
        @Option(names = "--subset-rows", description = "Target number of anchor rows (ROW_COUNT mode)") Integer subsetRows;
        @Option(names = "--subset-where", description = "Optional read-only SQL WHERE filter on anchor table") String subsetWhere;
        @Option(names = "--full-copy-tables", split = ",", description = "Reference tables copied in full during subsetting") List<String> fullCopyTables;
        @Option(names = "--exclude-tables", split = ",", description = "Tables excluded from downward subsetting") List<String> excludeTables;
        @Option(names = "--max-depth", description = "Max downward FK traversal depth from anchor") Integer maxDepth;
        @Option(names = "--max-children-per-parent", description = "Cap child rows pulled per parent FK during subsetting") Integer maxChildrenPerParent;
        @Option(names = "--no-downward", description = "Disable downward child traversal from anchor") boolean noDownward;
        @Option(names = "--no-upward", description = "Disable upward parent FK closure") boolean noUpward;
        @Option(names = "--subset-dry-run", description = "Print read-only subset row-count estimate and exit without copying") boolean subsetDryRun;
        @Option(names = "--drivers-dir") Path driversDir;

        @Override
        public Integer call() throws Exception {
            if (driversDir != null) DriverLoader.loadDriversFromDirectory(driversDir);
            JdbcSecurityValidator.validateJdbcUrl(sourceUrl);
            if (formats.contains(ExportFormat.JDBC)) {
                JdbcSecurityValidator.validateJdbcUrl(targetUrl);
                JdbcSecurityValidator.assertDistinctSourceAndTarget(sourceUrl, targetUrl, allowSameDb);
            }

            ProjectConfig cfg = new ProjectConfigLoader().load(projectFile);
            DialectType srcDialect = DialectRegistry.detectFromJdbcUrl(sourceUrl);
            SchemaModel schema = loadSchema(projectFile, null, srcDialect, null, null, null, null, driversDir);
            GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);
            MaskingConfig saved = cfg.getMasking();
            long seed = seedOverride != null ? seedOverride : (saved != null && saved.getSeed() != null ? saved.getSeed() : cfg.getSeed());
            DataMasker masker = new DataMasker(seed, Locale.forLanguageTag(cfg.getLocale()), maskSecret);
            MaskingConfig.FkHandlingMode effectiveFkMode = fkMode != null ? fkMode
                    : (saved != null ? saved.getFkMode() : MaskingConfig.FkHandlingMode.FK_COHERENT);
            int effectiveLimit = maxRows != null ? Math.max(0, maxRows)
                    : (saved != null ? saved.getDefaultMaxRowsPerTable() : 5_000);
            int effectiveBatch = batchSize != null && batchSize > 0 ? batchSize
                    : (saved != null && saved.getBatchCommitSize() != null ? saved.getBatchCommitSize() : cfg.getChunkCommitSize());
            cfg.setChunkCommitSize(effectiveBatch);
            int effectiveParallelism = parallelism != null && parallelism > 0 ? Math.clamp(parallelism, 1, 8)
                    : (saved != null ? saved.getParallelism() : 4);
            List<String> included = (tables != null && !tables.isEmpty()) ? tables
                    : (saved != null && !saved.getIncludedTables().isEmpty() ? saved.getIncludedTables() : cfg.getProjectTables());

            Map<String, Map<String, DataMasker.MaskStrategy>> masks = (saved != null && saved.getTables() != null && !saved.getTables().isEmpty())
                    ? saved.getTables()
                    : autoDetectMasks(schema);

            SubsetConfig subset = resolveSubsetConfig(saved, seed);
            Map<String, Map<String, FpeColumnConfig>> fpeOptions = saved != null ? saved.getFpeOptions() : Map.of();

            if (subsetDryRun) {
                if (subset == null || !subset.isEnabled() || subset.getAnchorTable() == null) {
                    throw new IllegalArgumentException("--subset-dry-run requires --anchor-table (or masking.subset enabled in YAML).");
                }
                try (Connection srcConn = DriverManager.getConnection(sourceUrl, sourceUser, sourcePassword)) {
                    RelationalSubsetResolver.SubsetEstimate est = new RelationalSubsetResolver()
                            .resolve(srcConn, srcDialect, schema, cfg, subset, sourceDataSourceId, seed)
                            .toEstimate();
                    System.out.printf("Smart Subset Estimate (anchor=%s, mode=%s, zeroOrphan=%s): %d / %d rows (%.1f%% reduction)%n",
                            est.anchorTable(), est.mode(), est.zeroOrphanGuaranteed(),
                            est.totalSelectedRows(), est.totalSourceRows(), est.reductionPct());
                    for (var pt : est.tables()) {
                        long src = est.sourceRowCounts().getOrDefault(pt.table(), 0L);
                        long sel = est.selectedRowCounts().getOrDefault(pt.table(), -1L);
                        System.out.printf("  - %-36s [%-18s] %s / %d%n",
                                pt.table(), pt.role(), sel >= 0 ? Long.toString(sel) : "FK-filtered", src);
                    }
                    for (String w : est.warnings()) System.out.println("  [WARN] " + w);
                }
                return 0;
            }

            JdbcCopyAndMaskRunner runner = new JdbcCopyAndMaskRunner();
            JdbcCopyAndMaskRunner.CopyMaskOptions opts = new JdbcCopyAndMaskRunner.CopyMaskOptions(
                    sourceDataSourceId, effectiveFkMode, revalidateFks, effectiveLimit, effectiveParallelism, included,
                    saved != null ? saved.getTableWhereClauses() : Map.of(),
                    saved != null ? saved.getTableRowLimits() : Map.of(),
                    subset, fpeOptions
            );
            List<TableDef> scopedTables = runner.resolveTargetTables(plan, opts);
            List<TableId> deleteOrder = new ArrayList<>(scopedTables.stream().map(TableDef::id).toList());
            Collections.reverse(deleteOrder);

            Files.createDirectories(outputDir);
            List<RowSink> sinks = new ArrayList<>();
            Connection targetConn = null;
            TargetFkManager fkManager = null;

            JdbcBatchExporter jdbcExporter = null;
            DialectType tgtDialect = srcDialect;
            try (Connection srcConn = DriverManager.getConnection(sourceUrl, sourceUser, sourcePassword)) {
                if (formats.contains(ExportFormat.JDBC)) {
                    tgtDialect = DialectRegistry.detectFromJdbcUrl(targetUrl);
                    BulkLoadOptions bulkOpts = BulkLoadOptions.of(bulkMode, effectiveBatch, preserveIds, allowLocalInfile);
                    String optimizedTargetUrl = BulkLoadOptions.optimizeJdbcUrl(targetUrl, tgtDialect, bulkOpts);
                    targetConn = DriverManager.getConnection(optimizedTargetUrl, targetUser, targetPassword);
                    if (effectiveFkMode == MaskingConfig.FkHandlingMode.DISABLE_TARGET_FKS) {
                        fkManager = new TargetFkManager(targetConn, tgtDialect, scopedTables, revalidateFks);
                        fkManager.suspendForeignKeys();
                    }
                    jdbcExporter = new JdbcBatchExporter(
                            targetConn, optimizedTargetUrl, cfg, tgtDialect, plan, loadMode, allowProdOverride,
                            outputDir.resolve("manifests"), sourceDataSourceId, preserveIds, deleteOrder
                    );
                    jdbcExporter.setBulkLoadOptions(bulkOpts);
                    sinks.add(jdbcExporter);
                }
                for (ExportFormat fmt : formats) {
                    switch (fmt) {
                        case JDBC -> {}
                        case SQL -> sinks.add(new SqlScriptExporter(outputDir.resolve("sql"), srcDialect, schema.dataSourceDialects(), true, cfg.getChunkCommitSize()));
                        case CSV -> sinks.add(new CsvExporter(outputDir.resolve("csv")));
                        case JSON -> sinks.add(new JsonExporter(outputDir.resolve("json"), false));
                        case NDJSON -> sinks.add(new JsonExporter(outputDir.resolve("ndjson"), true));
                        case PARQUET -> sinks.add(new ParquetExporter(outputDir.resolve("parquet")));
                    }
                }
                JdbcCopyAndMaskRunner.CopyMaskSummary summary;
                try (CompositeRowSink composite = new CompositeRowSink(sinks)) {
                    summary = runner.execute(srcConn, srcDialect, plan, opts, masks, masker, composite, null);
                }
                if (generateBulkScripts && formats.contains(ExportFormat.CSV)) {
                    List<Path> scripts = BulkLoadScriptGenerator.writeScripts(
                            outputDir.resolve("bulk-loaders"), outputDir.resolve("csv"),
                            plan, tgtDialect, schema.dataSourceDialects(), scopedTables);
                    System.out.printf("Wrote %d offline bulk-loader script(s) to %s%n",
                            scripts.size(), outputDir.resolve("bulk-loaders"));
                }
                if (jdbcExporter != null) {
                    printBulkLoadSummary(jdbcExporter.bulkLoadReport());
                }
                System.out.printf("Copy & Mask complete [%s]: copied %d rows, masked %d PII values (leaks=%d) -> %s%n",
                        summary.fkMode(), summary.totalRowsCopied(), summary.totalValuesMasked(),
                        summary.piiLeakChecksFailed(), summary.rowsByTable());
                return summary.piiLeakChecksFailed() > 0 ? 2 : 0;
            } finally {
                if (fkManager != null) fkManager.close();
                if (targetConn != null) targetConn.close();
            }
        }

        private SubsetConfig resolveSubsetConfig(MaskingConfig saved, long seed) {
            boolean cliOverride = (anchorTable != null && !anchorTable.isBlank())
                    || subsetMode != null || subsetPercent != null || subsetRows != null || subsetWhere != null
                    || (fullCopyTables != null && !fullCopyTables.isEmpty())
                    || (excludeTables != null && !excludeTables.isEmpty())
                    || maxDepth != null || maxChildrenPerParent != null || noDownward || noUpward;
            SubsetConfig base = saved != null ? saved.getSubset() : null;
            if (!cliOverride) {
                if (base == null || base.getSeed() != null) return base;
                SubsetConfig seeded = new SubsetConfig();
                seeded.setEnabled(base.isEnabled());
                seeded.setAnchorTable(base.getAnchorTable());
                seeded.setMode(base.getMode());
                seeded.setPercent(base.getPercent());
                seeded.setRowCount(base.getRowCount());
                seeded.setWhereClause(base.getWhereClause());
                seeded.setMaxAnchorRows(base.getMaxAnchorRows());
                seeded.setIncludeDownward(base.isIncludeDownward());
                seeded.setIncludeUpward(base.isIncludeUpward());
                seeded.setIncludeSelfRefAncestors(base.isIncludeSelfRefAncestors());
                seeded.setMaxDownwardDepth(base.getMaxDownwardDepth());
                seeded.setMaxChildrenPerParent(base.getMaxChildrenPerParent());
                seeded.setMaxRowsPerTable(base.getMaxRowsPerTable());
                seeded.setFullCopyTables(base.getFullCopyTables());
                seeded.setExcludedTables(base.getExcludedTables());
                seeded.setSeed(seed);
                return seeded;
            }
            SubsetConfig cfg = new SubsetConfig();
            if (base != null) {
                cfg.setEnabled(base.isEnabled());
                cfg.setAnchorTable(base.getAnchorTable());
                cfg.setMode(base.getMode());
                cfg.setPercent(base.getPercent());
                cfg.setRowCount(base.getRowCount());
                cfg.setWhereClause(base.getWhereClause());
                cfg.setMaxAnchorRows(base.getMaxAnchorRows());
                cfg.setIncludeDownward(base.isIncludeDownward());
                cfg.setIncludeUpward(base.isIncludeUpward());
                cfg.setIncludeSelfRefAncestors(base.isIncludeSelfRefAncestors());
                cfg.setMaxDownwardDepth(base.getMaxDownwardDepth());
                cfg.setMaxChildrenPerParent(base.getMaxChildrenPerParent());
                cfg.setMaxRowsPerTable(base.getMaxRowsPerTable());
                cfg.setFullCopyTables(base.getFullCopyTables());
                cfg.setExcludedTables(base.getExcludedTables());
                cfg.setSeed(base.getSeed());
            }
            if (anchorTable != null && !anchorTable.isBlank()) {
                cfg.setEnabled(true);
                cfg.setAnchorTable(anchorTable);
            }
            if (subsetMode != null) cfg.setMode(subsetMode);
            if (subsetPercent != null) cfg.setPercent(subsetPercent);
            if (subsetRows != null) cfg.setRowCount(subsetRows);
            if (subsetWhere != null) cfg.setWhereClause(subsetWhere);
            if (fullCopyTables != null && !fullCopyTables.isEmpty()) cfg.setFullCopyTables(fullCopyTables);
            if (excludeTables != null && !excludeTables.isEmpty()) cfg.setExcludedTables(excludeTables);
            if (maxDepth != null) cfg.setMaxDownwardDepth(maxDepth);
            if (maxChildrenPerParent != null) cfg.setMaxChildrenPerParent(maxChildrenPerParent);
            if (noDownward) cfg.setIncludeDownward(false);
            if (noUpward) cfg.setIncludeUpward(false);
            if (cfg.getSeed() == null) cfg.setSeed(seed);
            return cfg;
        }

        private static Map<String, Map<String, DataMasker.MaskStrategy>> autoDetectMasks(SchemaModel schema) {
            Map<String, Map<String, DataMasker.MaskStrategy>> m = new LinkedHashMap<>();
            for (DataMasker.DetectedPiiColumn pii : DataMasker.detectPiiColumns(schema.allTables())) {
                m.computeIfAbsent(pii.table(), _ -> new LinkedHashMap<>()).put(pii.column(), pii.strategy());
            }
            return m;
        }
    }

    static void printBulkLoadSummary(BulkLoadReport report) {
        if (report == null || report.tables().isEmpty()) return;
        System.out.printf("Bulk load [%s]: %d rows in %d ms (%.0f rows/sec)%n",
                report.requestedMode(), report.totalRows(), report.durationMs(), report.rowsPerSecond());
        for (BulkLoadReport.TableLoadStats t : report.tables()) {
            System.out.printf("  - %-36s [%-16s] %d rows (%.0f rows/s)%s%n",
                    t.table(), t.loader(), t.rows(), t.rowsPerSecond(),
                    t.fallbackReason() != null ? " — " + t.fallbackReason() : "");
        }
    }
}
