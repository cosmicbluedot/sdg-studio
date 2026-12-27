package dev.sdg.server;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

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
        RateLimitProperties rateLimit,
        ArtifactProperties artifacts,
        SecretProperties secrets,
        String redisUrl,
        Boolean allowInsecure,
        KmsProperties kms,
        AuditProperties audit,
        RetentionProperties retention,
        QuotaProperties quotas,
        ApprovalProperties approval,
        String pluginsDir
) {
    public record S3Properties(
            String endpoint,
            String bucket,
            String region,
            String prefix,
            String accessKey,
            String secretKey,
            String sessionToken,
            Boolean pathStyle,
            Boolean deleteLocalAfterUpload
    ) {
        public S3Properties {
            endpoint = endpoint == null ? "" : endpoint.trim();
            bucket = bucket == null ? "" : bucket.trim();
            region = (region == null || region.isBlank()) ? "us-east-1" : region.trim();
            prefix = prefix == null ? "sdg-artifacts" : prefix.trim();
            accessKey = accessKey == null ? "" : accessKey.trim();
            secretKey = secretKey == null ? "" : secretKey.trim();
            sessionToken = sessionToken == null ? "" : sessionToken.trim();
            pathStyle = pathStyle == null ? Boolean.TRUE : pathStyle;
            deleteLocalAfterUpload = deleteLocalAfterUpload == null ? Boolean.TRUE : deleteLocalAfterUpload;
        }

        public boolean isPathStyle() { return Boolean.TRUE.equals(pathStyle); }
        public boolean isDeleteLocalAfterUpload() { return Boolean.TRUE.equals(deleteLocalAfterUpload); }
    }

    public record ArtifactProperties(
            String backend,
            S3Properties s3
    ) {
        public ArtifactProperties {
            backend = (backend == null || backend.isBlank()) ? "filesystem" : backend.trim().toLowerCase();
            s3 = s3 == null ? new S3Properties("", "", "us-east-1", "sdg-artifacts", "", "", "", true, true) : s3;
        }

        public boolean isS3() { return "s3".equals(backend); }
    }

    public record SecretProperties(
            Boolean allowEnvRefs,
            List<String> allowedEnvPrefixes,
            Boolean allowFileRefs,
            String filesBaseDir,
            String vaultAddr,
            String vaultToken,
            String vaultNamespace,
            String vaultK8sRole,
            String vaultK8sAuthMount,
            String vaultK8sTokenPath,
            String encryptionKey,
            String awsRegion,
            String awsAccessKey,
            String awsSecretKey,
            String awsSessionToken,
            String awsEndpoint
    ) {
        @ConstructorBinding
        public SecretProperties {
            allowEnvRefs = allowEnvRefs == null ? Boolean.TRUE : allowEnvRefs;
            allowedEnvPrefixes = (allowedEnvPrefixes == null || allowedEnvPrefixes.isEmpty())
                    ? List.of("SDG_SECRET_", "SDG_DB_")
                    : allowedEnvPrefixes.stream().map(String::trim).filter(s -> !s.isEmpty()).toList();
            allowFileRefs = allowFileRefs == null ? Boolean.TRUE : allowFileRefs;
            filesBaseDir = (filesBaseDir == null || filesBaseDir.isBlank()) ? "/run/secrets" : filesBaseDir.trim();
            vaultAddr = vaultAddr == null ? "" : vaultAddr.trim();
            vaultToken = vaultToken == null ? "" : vaultToken.trim();
            vaultNamespace = vaultNamespace == null ? "" : vaultNamespace.trim();
            vaultK8sRole = vaultK8sRole == null ? "" : vaultK8sRole.trim();
            vaultK8sAuthMount = (vaultK8sAuthMount == null || vaultK8sAuthMount.isBlank())
                    ? "kubernetes" : vaultK8sAuthMount.trim();
            vaultK8sTokenPath = (vaultK8sTokenPath == null || vaultK8sTokenPath.isBlank())
                    ? "/var/run/secrets/kubernetes.io/serviceaccount/token" : vaultK8sTokenPath.trim();
            encryptionKey = encryptionKey == null ? "" : encryptionKey.trim();
            awsRegion = (awsRegion == null || awsRegion.isBlank()) ? "us-east-1" : awsRegion.trim();
            awsAccessKey = awsAccessKey == null ? "" : awsAccessKey.trim();
            awsSecretKey = awsSecretKey == null ? "" : awsSecretKey.trim();
            awsSessionToken = awsSessionToken == null ? "" : awsSessionToken.trim();
            awsEndpoint = awsEndpoint == null ? "" : awsEndpoint.trim();
        }

        public SecretProperties(
                Boolean allowEnvRefs,
                List<String> allowedEnvPrefixes,
                Boolean allowFileRefs,
                String filesBaseDir,
                String vaultAddr,
                String vaultToken,
                String vaultNamespace,
                String awsRegion,
                String awsAccessKey,
                String awsSecretKey,
                String awsSessionToken,
                String awsEndpoint
        ) {
            this(allowEnvRefs, allowedEnvPrefixes, allowFileRefs, filesBaseDir,
                    vaultAddr, vaultToken, vaultNamespace, "", "kubernetes",
                    "/var/run/secrets/kubernetes.io/serviceaccount/token", "",
                    awsRegion, awsAccessKey, awsSecretKey, awsSessionToken, awsEndpoint);
        }

        public boolean isEnvRefsAllowed() { return Boolean.TRUE.equals(allowEnvRefs); }
        public boolean isFileRefsAllowed() { return Boolean.TRUE.equals(allowFileRefs); }
        public boolean isVaultK8sAuthConfigured() { return !vaultAddr.isBlank() && !vaultK8sRole.isBlank(); }
        public boolean isVaultConfigured() { return !vaultAddr.isBlank() && (!vaultToken.isBlank() || !vaultK8sRole.isBlank()); }
        public boolean isAwsSecretsConfigured() { return !awsAccessKey.isBlank() && !awsSecretKey.isBlank(); }
        public boolean hasEncryptionKey() { return !encryptionKey.isBlank(); }
    }
    public record RateLimitProperties(
            Boolean enabled,
            Integer requestsPerMinute,
            Integer vendRequestsPerMinute,
            Integer rangeRequestsPerMinute
    ) {
        @ConstructorBinding
        public RateLimitProperties {
            enabled = enabled == null ? Boolean.TRUE : enabled;
            requestsPerMinute = (requestsPerMinute == null || requestsPerMinute < 1) ? Integer.valueOf(600) : requestsPerMinute;
            vendRequestsPerMinute = (vendRequestsPerMinute == null || vendRequestsPerMinute < 1) ? Integer.valueOf(1200) : vendRequestsPerMinute;
            rangeRequestsPerMinute = (rangeRequestsPerMinute == null || rangeRequestsPerMinute < 1) ? Integer.valueOf(1800) : rangeRequestsPerMinute;
        }

        public RateLimitProperties(
                Boolean enabled,
                Integer requestsPerMinute,
                Integer vendRequestsPerMinute
        ) {
            this(enabled, requestsPerMinute, vendRequestsPerMinute, 1800);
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
            maxPoolSize = (maxPoolSize == null || maxPoolSize < 1) ? Integer.valueOf(10) : maxPoolSize;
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

    public record KmsVaultProperties(
            String addr, String token, String namespace, String mount, String keyName, String dataKeyName
    ) {
        public KmsVaultProperties {
            addr = addr == null ? "" : addr.trim();
            token = token == null ? "" : token.trim();
            namespace = namespace == null ? "" : namespace.trim();
            mount = (mount == null || mount.isBlank()) ? "transit" : mount.trim();
            keyName = (keyName == null || keyName.isBlank()) ? "sdg-signing" : keyName.trim();
            dataKeyName = (dataKeyName == null || dataKeyName.isBlank()) ? "sdg-dek" : dataKeyName.trim();
        }
        public static KmsVaultProperties defaults() {
            return new KmsVaultProperties("", "", "", "transit", "sdg-signing", "sdg-dek");
        }
    }

    public record KmsAwsProperties(
            String region, String accessKey, String secretKey, String sessionToken,
            String signingKeyId, String dataKeyId, String endpoint
    ) {
        public KmsAwsProperties {
            region = (region == null || region.isBlank()) ? "us-east-1" : region.trim();
            accessKey = accessKey == null ? "" : accessKey.trim();
            secretKey = secretKey == null ? "" : secretKey.trim();
            sessionToken = sessionToken == null ? "" : sessionToken.trim();
            signingKeyId = signingKeyId == null ? "" : signingKeyId.trim();
            dataKeyId = dataKeyId == null ? "" : dataKeyId.trim();
            endpoint = endpoint == null ? "" : endpoint.trim();
        }
        public static KmsAwsProperties defaults() {
            return new KmsAwsProperties("us-east-1", "", "", "", "", "", "");
        }
    }

    public record KmsProperties(
            String provider, String attestationKeyPath, KmsVaultProperties vault, KmsAwsProperties aws
    ) {
        public KmsProperties {
            provider = (provider == null || provider.isBlank()) ? "auto" : provider.trim().toLowerCase();
            attestationKeyPath = attestationKeyPath == null ? "" : attestationKeyPath.trim();
            vault = vault == null ? KmsVaultProperties.defaults() : vault;
            aws = aws == null ? KmsAwsProperties.defaults() : aws;
        }
        public static KmsProperties defaults() {
            return new KmsProperties("auto", "", KmsVaultProperties.defaults(), KmsAwsProperties.defaults());
        }
    }

    public record AuditProperties(Boolean failClosed, Integer checkpointInterval) {
        public AuditProperties {
            failClosed = failClosed == null ? Boolean.TRUE : failClosed;
            checkpointInterval = (checkpointInterval == null || checkpointInterval < 1)
                    ? Integer.valueOf(100) : checkpointInterval;
        }
        public static AuditProperties defaults() { return new AuditProperties(true, 100); }
        public boolean isFailClosed() { return Boolean.TRUE.equals(failClosed); }
        public int effectiveCheckpointInterval() { return checkpointInterval != null ? checkpointInterval : 100; }
    }

    public record RetentionProperties(
            Boolean enabled, Integer maxAgeDays, Integer maxRunsPerProject,
            Long maxArtifactBytesPerProject, Boolean dryRun, String cron
    ) {
        public RetentionProperties {
            enabled = enabled == null ? Boolean.TRUE : enabled;
            maxAgeDays = maxAgeDays == null ? 30 : Math.max(0, maxAgeDays);
            maxRunsPerProject = maxRunsPerProject == null ? 100 : Math.max(0, maxRunsPerProject);
            maxArtifactBytesPerProject = maxArtifactBytesPerProject == null ? 0L : Math.max(0L, maxArtifactBytesPerProject);
            dryRun = dryRun == null ? Boolean.FALSE : dryRun;
            cron = (cron == null || cron.isBlank()) ? "0 0 3 * * *" : cron.trim();
        }
        public static RetentionProperties defaults() {
            return new RetentionProperties(true, 30, 100, 0L, false, "0 0 3 * * *");
        }
        public boolean isEnabled() { return Boolean.TRUE.equals(enabled); }
        public boolean isDryRun() { return Boolean.TRUE.equals(dryRun); }
    }

    public record QuotaProperties(Integer maxActiveRunsPerProject, Integer maxClusterActiveRuns) {
        public QuotaProperties {
            maxActiveRunsPerProject = (maxActiveRunsPerProject == null || maxActiveRunsPerProject < 1)
                    ? Integer.valueOf(4) : maxActiveRunsPerProject;
            maxClusterActiveRuns = (maxClusterActiveRuns == null || maxClusterActiveRuns < 1)
                    ? Integer.valueOf(16) : maxClusterActiveRuns;
        }
        public static QuotaProperties defaults() { return new QuotaProperties(4, 16); }
    }

    public record ApprovalProperties(
            Boolean requiredForProd, Boolean requiredForCopyMask,
            Integer ttlHours, Boolean allowSelfApprovalInNoneMode
    ) {
        public ApprovalProperties {
            requiredForProd = requiredForProd == null ? Boolean.FALSE : requiredForProd;
            requiredForCopyMask = requiredForCopyMask == null ? Boolean.FALSE : requiredForCopyMask;
            ttlHours = ttlHours == null ? 72 : Math.max(0, ttlHours);
            allowSelfApprovalInNoneMode = allowSelfApprovalInNoneMode == null ? Boolean.FALSE : allowSelfApprovalInNoneMode;
        }
        public static ApprovalProperties defaults() { return new ApprovalProperties(false, false, 72, false); }
        public boolean isRequiredForProd() { return Boolean.TRUE.equals(requiredForProd); }
        public boolean isRequiredForCopyMask() { return Boolean.TRUE.equals(requiredForCopyMask); }
        public boolean isAllowSelfApprovalInNoneMode() { return Boolean.TRUE.equals(allowSelfApprovalInNoneMode); }
    }

    @ConstructorBinding
    public SdgProperties {
        appName = (appName == null || appName.isBlank()) ? "SDG Studio" : appName.trim();
        workspacesDir = workspacesDir == null ? "./workspaces" : workspacesDir;
        driversDir = driversDir == null ? "./drivers" : driversDir;
        outputDir = outputDir == null ? "./output" : outputDir;
        runsDir = runsDir == null ? "./runs" : runsDir;
        examplesDir = examplesDir == null ? "./examples" : examplesDir;
        allowProjectDelete = allowProjectDelete == null ? Boolean.TRUE : allowProjectDelete;
        // Opt-in everywhere: runtime driver JAR upload is disabled by default in EVERY auth mode.
        allowDriverUpload = allowDriverUpload == null ? Boolean.FALSE : allowDriverUpload;
        allowMysqlLocalInfile = allowMysqlLocalInfile == null ? Boolean.FALSE : allowMysqlLocalInfile;
        allowPrivateJdbcHosts = allowPrivateJdbcHosts == null ? Boolean.TRUE : allowPrivateJdbcHosts;
        corsAllowedOrigins = corsAllowedOrigins == null
                ? List.of("http://localhost:*", "http://127.0.0.1:*")
                : corsAllowedOrigins.stream().map(String::trim).filter(s -> !s.isEmpty()).toList();
        maxConcurrentRuns = (maxConcurrentRuns == null || maxConcurrentRuns < 1) ? 4 : Math.min(maxConcurrentRuns, 128);
        runStaleTimeoutSeconds = (runStaleTimeoutSeconds == null || runStaleTimeoutSeconds < 15) ? Integer.valueOf(120) : runStaleTimeoutSeconds;
        storageMode = (storageMode == null || storageMode.isBlank()) ? "auto" : storageMode.trim().toLowerCase();
        metaDb = metaDb == null ? new MetaDbProperties("", "", "", "", "", "auto", 10) : metaDb;
        auth = auth == null ? new AuthProperties("none", null) : auth;
        rateLimit = rateLimit == null ? new RateLimitProperties(true, 600, 1200, 1800) : rateLimit;
        artifacts = artifacts == null ? new ArtifactProperties("filesystem", null) : artifacts;
        secrets = secrets == null ? new SecretProperties(true, null, true, "/run/secrets", "", "", "", "us-east-1", "", "", "", "") : secrets;
        redisUrl = redisUrl == null ? "" : redisUrl.trim();
        allowInsecure = allowInsecure == null ? Boolean.FALSE : allowInsecure;
        kms = kms == null ? KmsProperties.defaults() : kms;
        audit = audit == null ? AuditProperties.defaults() : audit;
        retention = retention == null ? RetentionProperties.defaults() : retention;
        quotas = quotas == null ? QuotaProperties.defaults() : quotas;
        approval = approval == null ? ApprovalProperties.defaults() : approval;
        pluginsDir = (pluginsDir == null || pluginsDir.isBlank()) ? "./plugins" : pluginsDir.trim();
    }

    /** Backwards-compatible constructor omitting {@code pluginsDir}. */
    public SdgProperties(
            String appName, String workspacesDir, String driversDir, String outputDir,
            String runsDir, String examplesDir, Boolean allowProjectDelete, Boolean allowDriverUpload,
            Boolean allowMysqlLocalInfile, Boolean allowPrivateJdbcHosts, List<String> corsAllowedOrigins,
            Integer maxConcurrentRuns, Integer runStaleTimeoutSeconds, String storageMode,
            MetaDbProperties metaDb, AuthProperties auth, RateLimitProperties rateLimit,
            ArtifactProperties artifacts, SecretProperties secrets, String redisUrl, Boolean allowInsecure,
            KmsProperties kms, AuditProperties audit, RetentionProperties retention,
            QuotaProperties quotas, ApprovalProperties approval
    ) {
        this(appName, workspacesDir, driversDir, outputDir, runsDir, examplesDir,
                allowProjectDelete, allowDriverUpload, allowMysqlLocalInfile, allowPrivateJdbcHosts,
                corsAllowedOrigins, maxConcurrentRuns, runStaleTimeoutSeconds, storageMode,
                metaDb, auth, rateLimit, artifacts, secrets, redisUrl, allowInsecure,
                kms, audit, retention, quotas, approval, "./plugins");
    }

    /** Backwards-compatible constructor omitting v0.10.0 governance sections. */
    public SdgProperties(
            String appName, String workspacesDir, String driversDir, String outputDir,
            String runsDir, String examplesDir, Boolean allowProjectDelete, Boolean allowDriverUpload,
            Boolean allowMysqlLocalInfile, Boolean allowPrivateJdbcHosts, List<String> corsAllowedOrigins,
            Integer maxConcurrentRuns, Integer runStaleTimeoutSeconds, String storageMode,
            MetaDbProperties metaDb, AuthProperties auth, RateLimitProperties rateLimit,
            ArtifactProperties artifacts, SecretProperties secrets, String redisUrl, Boolean allowInsecure
    ) {
        this(appName, workspacesDir, driversDir, outputDir, runsDir, examplesDir,
                allowProjectDelete, allowDriverUpload, allowMysqlLocalInfile, allowPrivateJdbcHosts,
                corsAllowedOrigins, maxConcurrentRuns, runStaleTimeoutSeconds, storageMode,
                metaDb, auth, rateLimit, artifacts, secrets, redisUrl, allowInsecure,
                null, null, null, null, null, "./plugins");
    }

    /** Backwards-compatible constructor omitting {@code allowInsecure}. */
    public SdgProperties(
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
            RateLimitProperties rateLimit,
            ArtifactProperties artifacts,
            SecretProperties secrets,
            String redisUrl
    ) {
        this(appName, workspacesDir, driversDir, outputDir, runsDir, examplesDir,
                allowProjectDelete, allowDriverUpload, allowMysqlLocalInfile, allowPrivateJdbcHosts,
                corsAllowedOrigins, maxConcurrentRuns, runStaleTimeoutSeconds, storageMode,
                metaDb, auth, rateLimit, artifacts, secrets, redisUrl, Boolean.FALSE,
                null, null, null, null, null, "./plugins");
    }

    /** Backwards-compatible constructor omitting artifact, secret, redis &amp; allowInsecure fields. */
    public SdgProperties(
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
        this(appName, workspacesDir, driversDir, outputDir, runsDir, examplesDir,
                allowProjectDelete, allowDriverUpload, allowMysqlLocalInfile, allowPrivateJdbcHosts,
                corsAllowedOrigins, maxConcurrentRuns, runStaleTimeoutSeconds, storageMode,
                metaDb, auth, rateLimit, null, null, "", Boolean.FALSE,
                null, null, null, null, null, "./plugins");
    }

    public boolean isProjectDeleteAllowed() {
        return Boolean.TRUE.equals(allowProjectDelete);
    }

    public boolean isDriverUploadAllowed() {
        return Boolean.TRUE.equals(allowDriverUpload);
    }

    public boolean isInsecureAllowed() {
        return Boolean.TRUE.equals(allowInsecure);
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
