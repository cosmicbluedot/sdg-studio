package dev.sdg.server;

import dev.sdg.server.storage.FilesystemArtifactStore;
import dev.sdg.server.storage.StorageConfiguration;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.sql.Connection;

/**
 * Readiness health indicator verifying metadata database connectivity (in database mode)
 * or artifact directory writability (in filesystem mode).
 */
@Component("sdgStorage")
public class SdgStorageHealthIndicator implements HealthIndicator {

    private final StorageConfiguration.StorageBackend backend;
    private final FilesystemArtifactStore artifactStore;

    public SdgStorageHealthIndicator(
            StorageConfiguration.StorageBackend backend,
            FilesystemArtifactStore artifactStore
    ) {
        this.backend = backend;
        this.artifactStore = artifactStore;
    }

    @Override
    public Health health() {
        DataSource ds = backend.managedDataSource();
        if (ds != null) {
            try (Connection c = ds.getConnection()) {
                if (c.isValid(2)) {
                    return Health.up()
                            .withDetail("mode", "database")
                            .withDetail("engine", backend.engineLabel())
                            .build();
                }
                return Health.down()
                        .withDetail("mode", "database")
                        .withDetail("reason", "Connection validation returned false")
                        .build();
            } catch (Exception e) {
                return Health.down()
                        .withDetail("mode", "database")
                        .withDetail("error", e.getClass().getSimpleName())
                        .build();
            }
        }
        boolean writable = Files.isWritable(artifactStore.outputRoot())
                && Files.isWritable(artifactStore.runsRoot());
        return (writable ? Health.up() : Health.down())
                .withDetail("mode", "filesystem")
                .withDetail("outputDir", artifactStore.outputRoot().toString())
                .build();
    }
}
