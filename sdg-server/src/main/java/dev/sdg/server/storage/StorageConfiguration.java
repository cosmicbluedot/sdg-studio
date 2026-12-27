package dev.sdg.server.storage;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.sdg.core.parser.DriverLoader;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.security.InMemorySecurityRepository;
import dev.sdg.server.security.JdbcSecurityRepository;
import dev.sdg.server.security.SecurityRepository;
import dev.sdg.server.security.ServerSecretService;
import dev.sdg.server.vending.FilesystemVendingStore;
import dev.sdg.server.vending.JdbcVendingStore;
import dev.sdg.server.vending.VendingStore;
import dev.sdg.server.webhooks.FilesystemWebhookStore;
import dev.sdg.server.webhooks.JdbcWebhookStore;
import dev.sdg.server.webhooks.WebhookStore;
import liquibase.integration.spring.SpringLiquibase;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ResourceLoader;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.util.List;
import java.util.Locale;

/**
 * Selects and wires either the enterprise JDBC metadata backend (HikariCP + Liquibase 4.x +
 * Spring {@link JdbcClient}) or the zero-dependency local filesystem backend based on
 * {@code sdg.storage-mode} and {@code sdg.meta-db.url}.
 */
@Configuration
public class StorageConfiguration {

    private static final Logger log = LoggerFactory.getLogger(StorageConfiguration.class);
    private static final String MASTER_CHANGELOG = "classpath:db/changelog/db.changelog-master.yaml";

    public record StorageBackend(
            WorkspaceStore workspaceStore,
            RunStore runStore,
            AuditStore auditStore,
            SecurityRepository securityRepository,
            VendingStore vendingStore,
            IdempotencyStore idempotencyStore,
            DistributedLockStore distributedLockStore,
            WebhookStore webhookStore,
            String engineLabel,
            HikariDataSource managedDataSource,
            TransactionTemplate transactionTemplate
    ) implements AutoCloseable {
        public StorageBackend(
                WorkspaceStore workspaceStore,
                RunStore runStore,
                AuditStore auditStore,
                SecurityRepository securityRepository,
                VendingStore vendingStore,
                IdempotencyStore idempotencyStore,
                DistributedLockStore distributedLockStore,
                WebhookStore webhookStore,
                String engineLabel,
                HikariDataSource managedDataSource
        ) {
            this(workspaceStore, runStore, auditStore, securityRepository, vendingStore,
                    idempotencyStore, distributedLockStore, webhookStore, engineLabel,
                    managedDataSource,
                    managedDataSource != null
                            ? new TransactionTemplate(new DataSourceTransactionManager(managedDataSource))
                            : null);
        }

        @Override
        public void close() {
            if (managedDataSource != null && !managedDataSource.isClosed()) {
                managedDataSource.close();
            }
        }
    }

    @Bean
    public FilesystemArtifactStore filesystemArtifactStore(SdgProperties props) throws IOException {
        return new FilesystemArtifactStore(props);
    }

    @Bean
    @org.springframework.context.annotation.Primary
    public ArtifactStore artifactStore(
            SdgProperties props,
            FilesystemArtifactStore filesystemArtifactStore,
            ServerSecretService secrets
    ) {
        if (props.artifacts().isS3()) {
            SdgProperties.S3Properties raw = props.artifacts().s3();
            SdgProperties.S3Properties resolved = new SdgProperties.S3Properties(
                    raw.endpoint(),
                    raw.bucket(),
                    raw.region(),
                    raw.prefix(),
                    secrets.resolve(raw.accessKey()),
                    secrets.resolve(raw.secretKey()),
                    secrets.resolve(raw.sessionToken()),
                    raw.pathStyle(),
                    raw.deleteLocalAfterUpload()
            );
            S3ArtifactStore s3Store = new S3ArtifactStore(filesystemArtifactStore, resolved);
            log.info("SDG artifact backend: {}", s3Store.backendLabel());
            return s3Store;
        }
        log.info("SDG artifact backend: {}", filesystemArtifactStore.backendLabel());
        return filesystemArtifactStore;
    }

    @Bean(destroyMethod = "close")
    public StorageBackend storageBackend(
            SdgProperties props,
            FilesystemArtifactStore filesystemArtifactStore,
            ArtifactStore artifactStore,
            ServerSecretService secrets,
            ResourceLoader resourceLoader
    ) throws Exception {
        if (!props.isDatabaseStorageEnabled()) {
            log.info("SDG storage mode: FILESYSTEM (workspacesDir={})", props.workspacesDir());
            return new StorageBackend(
                    new FilesystemWorkspaceStore(props),
                    new FilesystemRunStore(filesystemArtifactStore, artifactStore),
                    new LoggingAuditStore(props.audit().effectiveCheckpointInterval()),
                    new InMemorySecurityRepository(),
                    new FilesystemVendingStore(filesystemArtifactStore),
                    new FilesystemIdempotencyStore(filesystemArtifactStore),
                    new InMemoryDistributedLockStore(),
                    new FilesystemWebhookStore(filesystemArtifactStore, secrets.secretCipher()),
                    "Local Filesystem",
                    null
            );
        }

        SdgProperties.MetaDbProperties meta = props.metaDb();
        if (!meta.hasUrl()) {
            throw new IllegalStateException(
                    "SDG_STORAGE_MODE=database requires SDG_META_DB_URL (sdg.meta-db.url) to be configured.");
        }

        // Load any runtime drivers from driversDir as well (boot drivers come from -Dloader.path=/app/ext-drivers)
        Path driversDir = Path.of(props.driversDir());
        if (Files.isDirectory(driversDir)) {
            DriverLoader.loadDriversFromDirectory(driversDir);
        }

        HikariConfig hc = new HikariConfig();
        hc.setPoolName("sdg-meta-pool");
        hc.setJdbcUrl(meta.url());
        if (!meta.username().isBlank()) hc.setUsername(secrets.resolve(meta.username()));
        if (!meta.password().isEmpty()) hc.setPassword(secrets.resolve(meta.password()));
        if (!meta.driverClassName().isBlank()) hc.setDriverClassName(meta.driverClassName());
        if (!meta.schema().isBlank()) hc.setSchema(meta.schema());
        hc.setMaximumPoolSize(meta.maxPoolSize());
        hc.setMinimumIdle(Math.min(2, meta.maxPoolSize()));
        hc.setConnectionTimeout(15_000);

        HikariDataSource dataSource = new HikariDataSource(hc);
        try {
            String engineLabel = detectEngineLabel(dataSource);
            String migrationMode = meta.migrationMode();
            switch (migrationMode) {
                case "auto" -> {
                    log.info("SDG storage mode: DATABASE ({}, migration=auto) — running Liquibase schema migrations", engineLabel);
                    runLiquibaseMigrations(dataSource, meta.schema(), resourceLoader);
                }
                case "validate" -> {
                    log.info("SDG storage mode: DATABASE ({}, migration=validate) — DBA mode (ZERO DDL); verifying required tables", engineLabel);
                    validateRequiredTablesReadable(dataSource);
                }
                case "none" -> {
                    log.info("SDG storage mode: DATABASE ({}, migration=none) — skipping Liquibase and startup validation", engineLabel);
                }
                default -> throw new IllegalArgumentException(
                        "Unsupported sdg.meta-db.migration-mode='" + migrationMode + "'. Expected: auto, validate, or none.");
            }

            boolean useAnsiFetch = usesAnsiFetchPagination(engineLabel);
            JdbcClient jdbcClient = JdbcClient.create(dataSource);
            DataSourceTransactionManager txManager = new DataSourceTransactionManager(dataSource);
            TransactionTemplate txTemplate = new TransactionTemplate(txManager);
            DistributedLockStore distLockStore = new JdbcDistributedLockStore(jdbcClient);

            return new StorageBackend(
                    new JdbcWorkspaceStore(jdbcClient, txTemplate, props, engineLabel),
                    new JdbcRunStore(jdbcClient, artifactStore, props.effectiveRunStaleTimeoutSeconds(), useAnsiFetch),
                    new JdbcAuditStore(jdbcClient, txTemplate, distLockStore, useAnsiFetch,
                            props.audit().isFailClosed(), props.audit().effectiveCheckpointInterval()),
                    new JdbcSecurityRepository(jdbcClient, txTemplate, useAnsiFetch),
                    new JdbcVendingStore(jdbcClient, txTemplate, engineLabel, useAnsiFetch),
                    new JdbcIdempotencyStore(jdbcClient),
                    distLockStore,
                    new JdbcWebhookStore(jdbcClient, secrets.secretCipher()),
                    engineLabel,
                    dataSource,
                    txTemplate
            );
        } catch (Exception e) {
            dataSource.close();
            throw e;
        }
    }

    @Bean
    public WorkspaceStore workspaceStore(StorageBackend backend) {
        return backend.workspaceStore();
    }

    @Bean
    public RunStore runStore(StorageBackend backend) {
        return backend.runStore();
    }

    @Bean
    public AuditStore auditStore(StorageBackend backend) {
        return backend.auditStore();
    }

    @Bean
    public SecurityRepository securityRepository(StorageBackend backend) {
        return backend.securityRepository();
    }

    @Bean
    public VendingStore vendingStore(StorageBackend backend) {
        return backend.vendingStore();
    }

    @Bean
    public IdempotencyStore idempotencyStore(StorageBackend backend) {
        return backend.idempotencyStore();
    }

    @Bean
    public DistributedLockStore distributedLockStore(StorageBackend backend) {
        return backend.distributedLockStore();
    }

    @Bean
    public WebhookStore webhookStore(StorageBackend backend) {
        return backend.webhookStore();
    }

    private static void validateRequiredTablesReadable(DataSource dataSource) {
        List<String> missing = new java.util.ArrayList<>();
        try (Connection c = dataSource.getConnection()) {
            for (String table : MetaSchemaDdlExporter.REQUIRED_TABLES) {
                try (java.sql.Statement st = c.createStatement()) {
                    st.execute("SELECT 1 FROM " + table + " WHERE 1 = 0");
                } catch (Exception ex) {
                    missing.add(table);
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("Failed to validate metadata database connectivity: " + e.getMessage(), e);
        }
        if (!missing.isEmpty()) {
            throw new IllegalStateException(
                    "SDG metadata schema validation failed (migration-mode=validate, ZERO DDL executed). "
                            + "Missing or unreadable tables: " + String.join(", ", missing) + ". "
                            + "Export DBA SQL with: java -jar sdg-server.jar --export-meta-ddl <dialect> [--schema <schema>]");
        }
    }

    private static void runLiquibaseMigrations(
            DataSource dataSource,
            String schema,
            ResourceLoader resourceLoader
    ) throws Exception {
        SpringLiquibase liquibase = new SpringLiquibase();
        liquibase.setDataSource(dataSource);
        liquibase.setResourceLoader(resourceLoader);
        liquibase.setChangeLog(MASTER_CHANGELOG);
        if (schema != null && !schema.isBlank()) {
            liquibase.setDefaultSchema(schema);
        }
        liquibase.setShouldRun(true);
        liquibase.afterPropertiesSet();
    }

    private static boolean usesAnsiFetchPagination(String engineLabel) {
        if (engineLabel == null) return false;
        String lower = engineLabel.toLowerCase(Locale.ROOT);
        return lower.contains("sql server") || lower.contains("db2") || lower.contains("oracle");
    }

    private static String detectEngineLabel(DataSource dataSource) {
        try (Connection c = dataSource.getConnection()) {
            DatabaseMetaData md = c.getMetaData();
            String prod = md.getDatabaseProductName();
            String ver = md.getDatabaseProductVersion();
            if (ver != null && ver.length() > 24) {
                ver = ver.substring(0, 24).trim();
            }
            return ver != null && !ver.isBlank() ? prod + " " + ver : prod;
        } catch (Exception e) {
            return "Relational Database";
        }
    }
}
