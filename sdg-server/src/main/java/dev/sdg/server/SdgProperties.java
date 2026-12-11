package dev.sdg.server;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "sdg")
public record SdgProperties(
        String workspacesDir,
        String driversDir,
        String outputDir,
        String runsDir,
        String examplesDir,
        Boolean allowProjectDelete,
        Boolean allowDriverUpload,
        String storageMode,
        MetaDbProperties metaDb
) {
    public record MetaDbProperties(
            String url,
            String username,
            String password,
            String driverClassName,
            String schema,
            Integer maxPoolSize
    ) {
        public MetaDbProperties {
            url = url == null ? "" : url.trim();
            username = username == null ? "" : username.trim();
            password = password == null ? "" : password;
            driverClassName = driverClassName == null ? "" : driverClassName.trim();
            schema = schema == null ? "" : schema.trim();
            maxPoolSize = (maxPoolSize == null || maxPoolSize < 1) ? 10 : maxPoolSize;
        }

        public boolean hasUrl() {
            return !url.isBlank();
        }
    }

    public SdgProperties {
        workspacesDir = workspacesDir == null ? "./workspaces" : workspacesDir;
        driversDir = driversDir == null ? "./drivers" : driversDir;
        outputDir = outputDir == null ? "./output" : outputDir;
        runsDir = runsDir == null ? "./runs" : runsDir;
        examplesDir = examplesDir == null ? "./examples" : examplesDir;
        allowProjectDelete = allowProjectDelete == null ? Boolean.TRUE : allowProjectDelete;
        allowDriverUpload = allowDriverUpload == null ? Boolean.TRUE : allowDriverUpload;
        storageMode = (storageMode == null || storageMode.isBlank()) ? "auto" : storageMode.trim().toLowerCase();
        metaDb = metaDb == null ? new MetaDbProperties("", "", "", "", "", 10) : metaDb;
    }

    public boolean isProjectDeleteAllowed() {
        return Boolean.TRUE.equals(allowProjectDelete);
    }

    public boolean isDriverUploadAllowed() {
        return Boolean.TRUE.equals(allowDriverUpload);
    }

    /**
     * Resolves whether database persistence is active:
     * <ul>
     *   <li>{@code database} — explicitly enabled (requires {@code sdg.meta-db.url})</li>
     *   <li>{@code filesystem} — explicitly forced to local files</li>
     *   <li>{@code auto} — uses database whenever {@code sdg.meta-db.url} is configured, else filesystem</li>
     * </ul>
     */
    public boolean isDatabaseStorageEnabled() {
        if ("filesystem".equals(storageMode)) return false;
        if ("database".equals(storageMode)) return true;
        return metaDb.hasUrl();
    }
}
