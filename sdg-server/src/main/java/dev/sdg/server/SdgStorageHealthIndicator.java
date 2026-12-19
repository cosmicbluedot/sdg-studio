package dev.sdg.server;

import dev.sdg.server.storage.ArtifactStore;
import dev.sdg.server.storage.StorageConfiguration;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;

/**
 * Readiness health indicator verifying metadata database connectivity (in database mode)
 * and configured {@link ArtifactStore} backend health (local filesystem or S3 object storage).
 */
@Component("sdgStorage")
public class SdgStorageHealthIndicator implements HealthIndicator {

    private final StorageConfiguration.StorageBackend backend;
    private final ArtifactStore artifactStore;

    public SdgStorageHealthIndicator(
            StorageConfiguration.StorageBackend backend,
            ArtifactStore artifactStore
    ) {
        this.backend = backend;
        this.artifactStore = artifactStore;
    }

    @Override
    public Health health() {
        boolean artifactsOk = artifactStore.isHealthy();
        DataSource ds = backend.managedDataSource();
        if (ds != null) {
            try (Connection c = ds.getConnection()) {
                if (c.isValid(2)) {
                    return (artifactsOk ? Health.up() : Health.down())
                            .withDetail("mode", "database")
                            .withDetail("engine", backend.engineLabel())
                            .withDetail("artifacts", artifactStore.backendLabel())
                            .withDetail("artifactsHealthy", artifactsOk)
                            .build();
                }
                return Health.down()
                        .withDetail("mode", "database")
                        .withDetail("reason", "Connection validation returned false")
                        .withDetail("artifacts", artifactStore.backendLabel())
                        .build();
            } catch (Exception e) {
                return Health.down()
                        .withDetail("mode", "database")
                        .withDetail("error", e.getClass().getSimpleName())
                        .withDetail("artifacts", artifactStore.backendLabel())
                        .build();
            }
        }
        return (artifactsOk ? Health.up() : Health.down())
                .withDetail("mode", "filesystem")
                .withDetail("artifacts", artifactStore.backendLabel())
                .build();
    }
}
