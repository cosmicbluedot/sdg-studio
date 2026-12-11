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
        Boolean allowDriverUpload
) {
    public SdgProperties {
        workspacesDir = workspacesDir == null ? "./workspaces" : workspacesDir;
        driversDir = driversDir == null ? "./drivers" : driversDir;
        outputDir = outputDir == null ? "./output" : outputDir;
        runsDir = runsDir == null ? "./runs" : runsDir;
        examplesDir = examplesDir == null ? "./examples" : examplesDir;
        allowProjectDelete = allowProjectDelete == null ? Boolean.TRUE : allowProjectDelete;
        allowDriverUpload = allowDriverUpload == null ? Boolean.TRUE : allowDriverUpload;
    }

    public boolean isProjectDeleteAllowed() {
        return Boolean.TRUE.equals(allowProjectDelete);
    }

    public boolean isDriverUploadAllowed() {
        return Boolean.TRUE.equals(allowDriverUpload);
    }
}
