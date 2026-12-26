package dev.sdg.server.storage;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.sdg.server.SdgProperties;
import liquibase.integration.spring.SpringLiquibase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcRunStoreNullOutputDirRegressionTest {

    @TempDir
    Path tempDir;

    @Test
    void nullOrBlankOutputDirMustNeverFallBackToServerWorkingDirectory() throws Exception {
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl("jdbc:h2:mem:null_outdir_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        hc.setUsername("sa");
        hc.setPassword("");

        try (HikariDataSource ds = new HikariDataSource(hc)) {
            SpringLiquibase liquibase = new SpringLiquibase();
            liquibase.setDataSource(ds);
            liquibase.setResourceLoader(new DefaultResourceLoader());
            liquibase.setChangeLog("classpath:db/changelog/db.changelog-master.yaml");
            liquibase.setShouldRun(true);
            liquibase.afterPropertiesSet();

            SdgProperties props = new SdgProperties(
                    "SDG", tempDir.resolve("ws").toString(), tempDir.resolve("drv").toString(),
                    tempDir.resolve("out").toString(), tempDir.resolve("runs").toString(),
                    tempDir.resolve("ex").toString(), true, false, false, true,
                    List.of(), 4, 120, "database", null, null, null);
            FilesystemArtifactStore artifactStore = new FilesystemArtifactStore(props);
            JdbcClient jdbc = JdbcClient.create(ds);
            JdbcRunStore runStore = new JdbcRunStore(jdbc, artifactStore, 120, false);

            long now = Instant.now().toEpochMilli();
            jdbc.sql("""
                    INSERT INTO sdg_runs (run_id, project_name, run_kind, run_status, started_at, finished_at,
                                          formats_json, rows_emitted, output_dir, exported_files_json)
                    VALUES ('run-null-dir', 'ws', 'GENERATE', 'COMPLETED', :now, :now, '["SQL"]', 0, NULL, NULL)
                    """).param("now", now).update();

            RunRecord rec = runStore.findById("run-null-dir").orElseThrow();
            assertThat(rec.fileDetails()).isEmpty();
            assertThatThrownBy(() -> runStore.openArtifact("run-null-dir", "pom.xml"))
                    .isInstanceOf(NoSuchElementException.class);
            assertThatThrownBy(() -> runStore.openArtifactRange("run-null-dir", "pom.xml", 0L, 64L))
                    .isInstanceOf(NoSuchElementException.class);
        }
    }
}
