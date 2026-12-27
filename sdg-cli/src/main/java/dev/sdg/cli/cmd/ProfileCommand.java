package dev.sdg.cli.cmd;

import dev.sdg.cli.CliContext;
import dev.sdg.cli.DialectIdConverter;
import dev.sdg.cli.SdgCli;
import dev.sdg.cli.SecretResolver;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.parser.DriverLoader;
import dev.sdg.core.parser.JdbcSchemaIntrospector;
import dev.sdg.core.parser.SchemaInputDetector;
import dev.sdg.core.profiler.CsvProfileExtractor;
import dev.sdg.core.profiler.ProfileApplier;
import dev.sdg.core.profiler.StatisticalProfile;
import dev.sdg.core.profiler.ZeroPiiJdbcProfiler;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.security.JdbcSecurityValidator;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.*;
import java.util.concurrent.Callable;

@Command(name = "profile", description = "Run zero-PII statistical profiling from a live DB or CSVs (for air-gapped profile.json or sdg-project.yaml).")
public final class ProfileCommand implements Callable<Integer> {

    @ParentCommand SdgCli parent;
    @Option(names = "--jdbc-url") String jdbcUrl;
    @Option(names = "--user") String user;
    @Option(names = "--password") String password;
    @Option(names = "--password-env") String passwordEnv;
    @Option(names = "--password-stdin") boolean passwordStdin;
    @Option(names = "--dialect", converter = DialectIdConverter.class) DialectId dialect;
    @Option(names = "--schema") List<String> schemas;
    @Option(names = "--table") List<String> tables;
    @Option(names = "--drivers-dir") Path driversDir;
    @Option(names = "--csv") List<String> csvSpecs;
    @Option(names = {"-d", "--ddl"}) List<Path> ddlFiles;
    @Option(names = {"-o", "--output"}) Path outputPath;
    @Option(names = "--out-profile") Path outProfilePath;
    @Option(names = "--epsilon") Double epsilon;
    @Option(names = "--k-anonymity", defaultValue = "5") int kAnonymity;
    @Option(names = "--max-rows", defaultValue = "5000") int maxRows;
    @Option(names = "--seed", defaultValue = "42") long seed;
    @Option(names = "--overwrite") boolean overwrite;
    @Option(names = "--no-pii") boolean noPii;
    @Option(names = "--apply-masking") boolean applyMasking;

    @Override
    public Integer call() throws Exception {
        CliContext ctx = parent.ctx;
        ctx.ensurePluginsLoaded();
        boolean hasJdbc = jdbcUrl != null && !jdbcUrl.isBlank();
        boolean hasCsv = csvSpecs != null && !csvSpecs.isEmpty();
        if (!hasJdbc && !hasCsv) {
            throw new IllegalArgumentException("Specify either --jdbc-url or one or more --csv inputs.");
        }
        if (outputPath == null && outProfilePath == null) {
            throw new IllegalArgumentException("Specify --out-profile <profile.json> and/or -o <sdg-project.yaml>.");
        }
        Path outputFileName = outputPath != null ? outputPath.getFileName() : null;
        boolean outputIsJson = outputFileName != null && outputFileName.toString().toLowerCase(Locale.ROOT).endsWith(".json");
        Path jsonTarget = outProfilePath != null ? outProfilePath : (outputIsJson ? outputPath : null);
        Path yamlTarget = (outputPath != null && !outputIsJson) ? outputPath : null;
        String resolvedPass = SecretResolver.resolve(password, passwordEnv, passwordStdin, null);

        StatisticalProfile.PrivacySettings privacy = new StatisticalProfile.PrivacySettings(
                epsilon != null && epsilon > 0.0, epsilon, kAnonymity, 25, maxRows, true, seed);

        StatisticalProfile profile;
        SchemaModel schema = null;
        DialectId effectiveDialect = dialect;
        if (hasJdbc) {
            if (driversDir != null) DriverLoader.loadDriversFromDirectory(driversDir);
            JdbcSecurityValidator.validateJdbcUrl(jdbcUrl);
            effectiveDialect = dialect != null ? dialect : DialectRegistry.detectDialectIdFromJdbcUrl(jdbcUrl);
            try (Connection conn = DriverManager.getConnection(jdbcUrl, user, resolvedPass)) {
                schema = new JdbcSchemaIntrospector().introspect(conn, effectiveDialect, schemas, tables);
                profile = new ZeroPiiJdbcProfiler().profileSchema(conn, schema, privacy);
            }
        } else {
            if (ddlFiles != null && !ddlFiles.isEmpty()) {
                schema = SchemaInputDetector.parse(ddlFiles, effectiveDialect != null ? effectiveDialect : DialectId.GENERIC);
            }
            Map<String, Path> csvMap = new LinkedHashMap<>();
            for (String spec : csvSpecs) {
                int eq = spec.indexOf('=');
                if (eq > 0 && eq < spec.length() - 1) {
                    csvMap.put(spec.substring(0, eq).trim(), Path.of(spec.substring(eq + 1).trim()));
                } else {
                    Path p = Path.of(spec.trim());
                    Path fileName = p.getFileName();
                    String tableName = fileName != null ? fileName.toString() : p.toString();
                    csvMap.put(CsvProfileExtractor.stripCsvExtension(tableName), p);
                }
            }
            profile = new CsvProfileExtractor().profileFiles(csvMap, schema, privacy);
        }

        if (jsonTarget != null) {
            Path jsonParent = jsonTarget.getParent();
            if (jsonParent != null) Files.createDirectories(jsonParent);
            Files.writeString(jsonTarget, profile.toJson());
            ctx.info(String.format("Wrote zero-PII profile (%d table(s), %d PII finding(s)) to: %s",
                    profile.tables().size(), profile.piiFindings().size(), jsonTarget));
        }
        if (yamlTarget != null) {
            ProjectConfigLoader loader = new ProjectConfigLoader();
            ProjectConfig cfg = Files.exists(yamlTarget) ? loader.load(yamlTarget) : new ProjectConfig();
            if (effectiveDialect != null) cfg.setDialectId(effectiveDialect);
            ProfileApplier.ApplyOptions opts = new ProfileApplier.ApplyOptions(
                    true, true, true, true, true, true, true, true, true, !noPii, applyMasking, overwrite);
            ProfileApplier.ApplyProfileResult applied = ProfileApplier.apply(cfg, schema, profile, opts);
            loader.save(applied.updatedConfig(), yamlTarget);
            ctx.info("Saved profiled project configuration to: " + yamlTarget + " " + applied.countsByKind());
        }
        if (ctx.json) {
            ctx.printJson(Map.of(
                    "tables", profile.tables().size(),
                    "piiFindings", profile.piiFindings().size(),
                    "profilePath", jsonTarget != null ? jsonTarget.toString() : "",
                    "yamlPath", yamlTarget != null ? yamlTarget.toString() : ""
            ));
        }
        return 0;
    }
}
