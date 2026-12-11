package dev.sdg.server.storage;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.sdg.core.parser.DriverLoader;
import dev.sdg.server.SdgProperties;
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
            HikariDataSource managedDataSource
    ) implements AutoCloseable {
        @Override
        public void close() {
            if (managedDataSource != null && !managedDataSource.isClosed()) {
                managedDataSource.close();
            }
        }
    }

    @Bean
    public FilesystemArtifactStore artifactStore(SdgProperties props) throws IOException {
        return new FilesystemArtifactStore(props);
    }

    @Bean(destroyMethod = "close")
    public StorageBackend storageBackend(
            SdgProperties props,
            FilesystemArtifactStore artifactStore,
            ResourceLoader resourceLoader
    ) throws Exception {
        if (!props.isDatabaseStorageEnabled()) {
            log.info("SDG storage mode: FILESYSTEM (workspacesDir={})", props.workspacesDir());
            return new StorageBackend(
                    new FilesystemWorkspaceStore(props),
                    new FilesystemRunStore(artifactStore),
                    new LoggingAuditStore(),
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
        if (!meta.username().isBlank()) hc.setUsername(meta.username());
        if (!meta.password().isEmpty()) hc.setPassword(meta.password());
        if (!meta.driverClassName().isBlank()) hc.setDriverClassName(meta.driverClassName());
        hc.setMaximumPoolSize(meta.maxPoolSize());
        hc.setMinimumIdle(Math.min(2, meta.maxPoolSize()));
        hc.setConnectionTimeout(15_000);

        HikariDataSource dataSource = new HikariDataSource(hc);
        try {
            String engineLabel = detectEngineLabel(dataSource);
            log.info("SDG storage mode: DATABASE ({}) — running Liquibase schema migrations", engineLabel);

            runLiquibaseMigrations(dataSource, meta.schema(), resourceLoader);

            JdbcClient jdbcClient = JdbcClient.create(dataSource);
            DataSourceTransactionManager txManager = new DataSourceTransactionManager(dataSource);
            TransactionTemplate txTemplate = new TransactionTemplate(txManager);

            return new StorageBackend(
                    new JdbcWorkspaceStore(jdbcClient, txTemplate, props, engineLabel),
                    new JdbcRunStore(jdbcClient, artifactStore),
                    new JdbcAuditStore(jdbcClient),
                    dataSource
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
