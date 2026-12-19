package dev.sdg.server;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

@ConfigurationProperties(prefix = "sdg")
public record SdgProperties(
        String appName,
        String workspacesDir,
        String driversDir,
        String outputDir,
        String runsDir,
        String examplesDir,
        Boolean allowProjectDelete,
        Boolean allowDriverUpload,
        Boolean allowMysqlLocalInfile,
        Boolean allowPrivateJdbcHosts,
        List<String> corsAllowedOrigins,
        Integer maxConcurrentRuns,
        Integer runStaleTimeoutSeconds,
        String storageMode,
        MetaDbProperties metaDb,
        AuthProperties auth,
        RateLimitProperties rateLimit
) {
    public record RateLimitProperties(
            Boolean enabled,
            Integer requestsPerMinute,
            Integer vendRequestsPerMinute
    ) {
        public RateLimitProperties {
            enabled = enabled == null ? Boolean.TRUE : enabled;
            requestsPerMinute = (requestsPerMinute == null || requestsPerMinute < 1) ? 600 : requestsPerMinute;
            vendRequestsPerMinute = (vendRequestsPerMinute == null || vendRequestsPerMinute < 1) ? 1200 : vendRequestsPerMinute;
        }

        public boolean isEnabled() {
            return Boolean.TRUE.equals(enabled);
        }
    }
    public record MetaDbProperties(
            String url,
            String username,
            String password,
            String driverClassName,
            String schema,
            String migrationMode,
            Integer maxPoolSize
    ) {
        public MetaDbProperties {
            url = url == null ? "" : url.trim();
            username = username == null ? "" : username.trim();
            password = password == null ? "" : password;
            driverClassName = driverClassName == null ? "" : driverClassName.trim();
            schema = schema == null ? "" : schema.trim();
            migrationMode = (migrationMode == null || migrationMode.isBlank())
                    ? "auto" : migrationMode.trim().toLowerCase();
            maxPoolSize = (maxPoolSize == null || maxPoolSize < 1) ? 10 : maxPoolSize;
        }

        public boolean hasUrl() {
            return !url.isBlank();
        }
    }

    public record OidcProperties(
            String providerName,
            String issuerUri,
            String backchannelUri,
            String clientId,
            String clientSecret,
            String groupsClaim,
            String rolesClaim,
            List<String> adminRoles,
            List<String> adminGroups,
            List<String> adminEmails
    ) {
        public OidcProperties {
            providerName = (providerName == null || providerName.isBlank()) ? "OIDC SSO" : providerName.trim();
            issuerUri = issuerUri == null ? "" : trimTrailingSlash(issuerUri.trim());
            backchannelUri = backchannelUri == null ? "" : trimTrailingSlash(backchannelUri.trim());
            clientId = clientId == null ? "" : clientId.trim();
            clientSecret = clientSecret == null ? "" : clientSecret;
            groupsClaim = (groupsClaim == null || groupsClaim.isBlank()) ? "groups" : groupsClaim.trim();
            rolesClaim = (rolesClaim == null || rolesClaim.isBlank()) ? "roles" : rolesClaim.trim();
            adminRoles = adminRoles == null ? List.of("APP_ADMIN", "SDG_ADMIN") : List.copyOf(adminRoles);
            adminGroups = adminGroups == null ? List.of("sdg-admins", "/sdg-admins") : List.copyOf(adminGroups);
            adminEmails = adminEmails == null ? List.of() : List.copyOf(adminEmails);
        }

        public String effectiveBackchannelUri() {
            return !backchannelUri.isBlank() ? backchannelUri : issuerUri;
        }

        private static String trimTrailingSlash(String s) {
            return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
        }
    }

    public record AuthProperties(
            String mode,
            OidcProperties oidc
    ) {
        public AuthProperties {
            mode = (mode == null || mode.isBlank()) ? "none" : mode.trim().toLowerCase();
            oidc = oidc == null
                    ? new OidcProperties("OIDC SSO", "", "", "", "", "groups", "roles",
                        List.of("APP_ADMIN", "SDG_ADMIN"), List.of("sdg-admins", "/sdg-admins"), List.of())
                    : oidc;
        }

        public boolean isOidc() { return "oidc".equals(mode); }
        public boolean isDev() { return "dev".equals(mode); }
        public boolean isNone() { return !isOidc() && !isDev(); }
    }

    public SdgProperties {
        appName = (appName == null || appName.isBlank()) ? "SDG Studio" : appName.trim();
        workspacesDir = workspacesDir == null ? "./workspaces" : workspacesDir;
        driversDir = driversDir == null ? "./drivers" : driversDir;
        outputDir = outputDir == null ? "./output" : outputDir;
        runsDir = runsDir == null ? "./runs" : runsDir;
        examplesDir = examplesDir == null ? "./examples" : examplesDir;
        allowProjectDelete = allowProjectDelete == null ? Boolean.TRUE : allowProjectDelete;
        // Nullable by design: defaults to enabled in local/dev modes and disabled in OIDC mode
        allowMysqlLocalInfile = allowMysqlLocalInfile == null ? Boolean.FALSE : allowMysqlLocalInfile;
        allowPrivateJdbcHosts = allowPrivateJdbcHosts == null ? Boolean.TRUE : allowPrivateJdbcHosts;
        corsAllowedOrigins = corsAllowedOrigins == null
                ? List.of("http://localhost:*", "http://127.0.0.1:*")
                : corsAllowedOrigins.stream().map(String::trim).filter(s -> !s.isEmpty()).toList();
        maxConcurrentRuns = (maxConcurrentRuns == null || maxConcurrentRuns < 1) ? 4 : Math.min(maxConcurrentRuns, 128);
        runStaleTimeoutSeconds = (runStaleTimeoutSeconds == null || runStaleTimeoutSeconds < 15) ? 120 : runStaleTimeoutSeconds;
        storageMode = (storageMode == null || storageMode.isBlank()) ? "auto" : storageMode.trim().toLowerCase();
        metaDb = metaDb == null ? new MetaDbProperties("", "", "", "", "", "auto", 10) : metaDb;
        auth = auth == null ? new AuthProperties("none", null) : auth;
        rateLimit = rateLimit == null ? new RateLimitProperties(true, 600, 1200) : rateLimit;
    }

    public boolean isProjectDeleteAllowed() {
        return Boolean.TRUE.equals(allowProjectDelete);
    }

    public boolean isDriverUploadAllowed() {
        return allowDriverUpload != null ? allowDriverUpload : !auth.isOidc();
    }

    public boolean isMysqlLocalInfileAllowed() {
        return Boolean.TRUE.equals(allowMysqlLocalInfile);
    }

    public boolean isPrivateJdbcHostsAllowed() {
        return Boolean.TRUE.equals(allowPrivateJdbcHosts);
    }

    public int effectiveMaxConcurrentRuns() {
        return maxConcurrentRuns != null ? maxConcurrentRuns : 4;
    }

    public int effectiveRunStaleTimeoutSeconds() {
        return runStaleTimeoutSeconds != null ? runStaleTimeoutSeconds : 120;
    }

    public boolean isDatabaseStorageEnabled() {
        if ("filesystem".equals(storageMode)) return false;
        if ("database".equals(storageMode)) return true;
        return metaDb.hasUrl();
    }
}
