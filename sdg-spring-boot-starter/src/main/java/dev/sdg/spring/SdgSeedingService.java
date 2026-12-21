package dev.sdg.spring;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.ExistingKeyProvider;
import dev.sdg.core.generator.QualityReport;
import dev.sdg.core.generator.SyntheticDataGenerator;
import dev.sdg.core.parser.DdlSchemaParser;
import dev.sdg.core.parser.JdbcSchemaIntrospector;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.exporters.BulkLoadMode;
import dev.sdg.exporters.BulkLoadOptions;
import dev.sdg.exporters.JdbcBatchExporter;
import dev.sdg.exporters.JdbcExistingKeyProvider;
import dev.sdg.exporters.JdbcRunRollback;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import java.util.UUID;

/**
 * Programmatic Spring service for deterministic synthetic data seeding and surgical rollback
 * against any Spring-managed {@link DataSource} (Testcontainers, H2, PostgreSQL, MySQL, SQL Server, DB2).
 */
public class SdgSeedingService {

    private static final Logger log = LoggerFactory.getLogger(SdgSeedingService.class);

    public record SeedOptions(
            Long seedOverride,
            JdbcBatchExporter.LoadMode loadMode,
            boolean introspectLive,
            List<String> schemas,
            boolean allowProdOverride,
            BulkLoadMode bulkLoadMode
    ) {
        public SeedOptions(
                Long seedOverride,
                JdbcBatchExporter.LoadMode loadMode,
                boolean introspectLive,
                List<String> schemas,
                boolean allowProdOverride
        ) {
            this(seedOverride, loadMode, introspectLive, schemas, allowProdOverride, BulkLoadMode.AUTO);
        }

        public static SeedOptions defaults() {
            return new SeedOptions(null, JdbcBatchExporter.LoadMode.APPEND, false, List.of(), false, BulkLoadMode.AUTO);
        }
    }

    public record SeedReceipt(
            String runId,
            QualityReport report,
            Path manifestPath
    ) {}

    private final ResourceLoader resourceLoader;
    private final DdlSchemaParser ddlParser;
    private final ProjectConfigLoader configLoader;
    private final JdbcSchemaIntrospector introspector;
    private final SyntheticDataGenerator generator;

    public SdgSeedingService() {
        this(new DefaultResourceLoader(), new DdlSchemaParser(), new ProjectConfigLoader(),
                new JdbcSchemaIntrospector(), new SyntheticDataGenerator());
    }

    public SdgSeedingService(
            ResourceLoader resourceLoader,
            DdlSchemaParser ddlParser,
            ProjectConfigLoader configLoader,
            JdbcSchemaIntrospector introspector,
            SyntheticDataGenerator generator
    ) {
        this.resourceLoader = resourceLoader;
        this.ddlParser = ddlParser;
        this.configLoader = configLoader;
        this.introspector = introspector;
        this.generator = generator;
    }

    public SeedReceipt seed(DataSource dataSource, String projectLocation) throws Exception {
        return seed(dataSource, projectLocation, SeedOptions.defaults());
    }

    public SeedReceipt seed(DataSource dataSource, String projectLocation, SeedOptions options) throws Exception {
        SeedOptions opts = options != null ? options : SeedOptions.defaults();
        Resource yamlRes = resolveResource(projectLocation);
        if (!yamlRes.exists()) {
            throw new IllegalArgumentException("SDG project YAML not found: " + projectLocation);
        }
        String yamlText = yamlRes.getContentAsString(StandardCharsets.UTF_8);
        ProjectConfig cfg = configLoader.parseYaml(yamlText);
        if (opts.seedOverride() != null) {
            cfg.setSeed(opts.seedOverride());
        }

        Path workspaceDir = tryResolveWorkspaceDir(yamlRes);
        Path manifestDir = Files.createTempDirectory("sdg-spring-runs-");

        try (Connection conn = dataSource.getConnection()) {
            String jdbcUrl = conn.getMetaData().getURL();
            DialectType dialect = cfg.getDialect() != null
                    ? cfg.getDialect()
                    : DialectRegistry.detectFromJdbcUrl(jdbcUrl);

            SchemaModel schema;
            if (opts.introspectLive() || cfg.getDdlFiles().isEmpty()) {
                schema = introspector.introspect(conn, dialect, opts.schemas());
            } else {
                schema = parseRelativeDdls(yamlRes, cfg.getDdlFiles(), dialect);
            }

            GenerationPlan plan = new DependencyPlanner().plan(schema, cfg);
            ExistingKeyProvider keyProvider = new JdbcExistingKeyProvider(conn, dialect);

            try (JdbcBatchExporter exporter = new JdbcBatchExporter(
                    conn, jdbcUrl, cfg, dialect, plan,
                    opts.loadMode() != null ? opts.loadMode() : JdbcBatchExporter.LoadMode.APPEND,
                    opts.allowProdOverride(), manifestDir, null
            )) {
                BulkLoadMode mode = opts.bulkLoadMode() != null ? opts.bulkLoadMode() : BulkLoadMode.AUTO;
                exporter.setBulkLoadOptions(BulkLoadOptions.of(mode, cfg.getChunkCommitSize(), false, false));
                QualityReport report = generator.generate(schema, cfg, exporter, workspaceDir, keyProvider);
                return new SeedReceipt(exporter.runId(), report, exporter.manifestPath());
            }
        }
    }

    public JdbcRunRollback.RollbackResult rollback(DataSource dataSource, SeedReceipt receipt) throws Exception {
        if (receipt == null || receipt.manifestPath() == null || !Files.exists(receipt.manifestPath())) {
            return new JdbcRunRollback.RollbackResult("none", 0, java.util.Map.of());
        }
        try (Connection conn = dataSource.getConnection()) {
            return new JdbcRunRollback().rollback(conn, receipt.manifestPath(), 2000);
        } finally {
            try {
                Path manifestPath = receipt.manifestPath();
                Files.deleteIfExists(manifestPath);
                Path manifestParent = manifestPath.getParent();
                if (manifestParent != null) {
                    Files.deleteIfExists(manifestParent);
                }
            } catch (IOException e) {
                log.debug("Failed to delete temporary rollback manifest {}: {}", receipt.manifestPath(), e.getMessage());
            }
        }
    }

    private Resource resolveResource(String location) {
        if (location.startsWith("classpath:") || location.startsWith("file:")) {
            return resourceLoader.getResource(location);
        }
        Path asPath = Path.of(location);
        if (Files.exists(asPath)) {
            return resourceLoader.getResource(asPath.toUri().toString());
        }
        return resourceLoader.getResource("classpath:" + location);
    }

    private SchemaModel parseRelativeDdls(Resource yamlRes, List<String> ddlFiles, DialectType dialect) throws IOException {
        StringBuilder combined = new StringBuilder();
        for (String rel : ddlFiles) {
            Resource ddlRes = yamlRes.createRelative(rel);
            if (!ddlRes.exists()) {
                throw new IllegalArgumentException("DDL file '" + rel + "' not found relative to " + yamlRes.getDescription());
            }
            combined.append(ddlRes.getContentAsString(StandardCharsets.UTF_8)).append("\n;\n");
        }
        return ddlParser.parse(combined.toString(), dialect);
    }

    private static Path tryResolveWorkspaceDir(Resource yamlRes) {
        try {
            if (yamlRes.isFile()) {
                return yamlRes.getFile().toPath().getParent();
            }
        } catch (IOException ignored) {}
        return null;
    }
}
