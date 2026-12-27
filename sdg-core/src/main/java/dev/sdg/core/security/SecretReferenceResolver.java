package dev.sdg.core.security;

import dev.sdg.core.api.PublicApi;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.*;
import java.util.function.Function;

/**
 * Resolves server-side and CLI named secret references without persisting cleartext passwords.
 *
 * <p>Supported reference schemes:
 * <ul>
 *   <li>{@code env:SDG_DB_QA_PASS} — process environment variable (enforces {@code allowedEnvPrefixes} allowlist in server mode so unrelated server secrets such as OIDC client secrets cannot be exfiltrated)</li>
 *   <li>{@code file:qa_db_pass} or {@code file:/run/secrets/qa_db_pass} — Kubernetes CSI / Docker / Podman mounted secret file strictly confined under {@code filesBaseDir}</li>
 *   <li>{@code vault:secret/data/sdg/qa-pg#password} (or {@code vault:secret/sdg/qa-pg#password}) — HashiCorp Vault KV v2 HTTP API</li>
 *   <li>{@code aws-sm:prod/qa-db#password} (or {@code aws-sm:prod/qa-db}) — AWS Secrets Manager via pure-Java SigV4</li>
 *   <li>{@code rds-iam:us-east-1/dbuser@mydb.rds.amazonaws.com:5432} — AWS RDS IAM DB auth token</li>
 *   <li>{@code vault-db:database/creds/readonly} — HashiCorp Vault dynamic DB credentials</li>
 * </ul>
 * Values not starting with one of the above prefixes are returned verbatim.</p>
 */
@PublicApi
public final class SecretReferenceResolver {

    public static final String PREFIX_ENV = "env:";
    public static final String PREFIX_FILE = "file:";
    public static final String PREFIX_VAULT = "vault:";
    public static final String PREFIX_AWS_SM = "aws-sm:";
    public static final String PREFIX_RDS_IAM = "rds-iam:";
    public static final String PREFIX_VAULT_DB = "vault-db:";
    private static final long MAX_SECRET_FILE_BYTES = 64 * 1024;

    public record Config(
            boolean allowEnvRefs,
            List<String> allowedEnvPrefixes,
            boolean allowFileRefs,
            Path filesBaseDir,
            String vaultAddr,
            String vaultToken,
            String vaultNamespace,
            String vaultK8sRole,
            String vaultK8sAuthMount,
            Path vaultK8sTokenPath,
            String awsRegion,
            String awsAccessKey,
            String awsSecretKey,
            String awsSessionToken,
            String awsEndpoint,
            boolean allowPrivateNetworks
    ) {
        public Config {
            allowedEnvPrefixes = allowedEnvPrefixes == null ? List.of() : List.copyOf(allowedEnvPrefixes);
            filesBaseDir = filesBaseDir == null ? Path.of("/run/secrets") : filesBaseDir;
            vaultAddr = vaultAddr == null ? "" : trimTrailingSlash(vaultAddr.trim());
            vaultToken = vaultToken == null ? "" : vaultToken.trim();
            vaultNamespace = vaultNamespace == null ? "" : vaultNamespace.trim();
            vaultK8sRole = vaultK8sRole == null ? "" : vaultK8sRole.trim();
            vaultK8sAuthMount = (vaultK8sAuthMount == null || vaultK8sAuthMount.isBlank())
                    ? "kubernetes" : vaultK8sAuthMount.trim().replaceAll("^/+|/+$", "");
            vaultK8sTokenPath = vaultK8sTokenPath == null
                    ? Path.of("/var/run/secrets/kubernetes.io/serviceaccount/token") : vaultK8sTokenPath;
            awsRegion = (awsRegion == null || awsRegion.isBlank()) ? "us-east-1" : awsRegion.trim();
            awsAccessKey = awsAccessKey == null ? "" : awsAccessKey.trim();
            awsSecretKey = awsSecretKey == null ? "" : awsSecretKey.trim();
            awsSessionToken = awsSessionToken == null ? "" : awsSessionToken.trim();
            awsEndpoint = awsEndpoint == null ? "" : trimTrailingSlash(awsEndpoint.trim());
        }

        /** Backwards-compatible 15-argument constructor defaulting {@code allowPrivateNetworks} to {@code true}. */
        public Config(
                boolean allowEnvRefs,
                List<String> allowedEnvPrefixes,
                boolean allowFileRefs,
                Path filesBaseDir,
                String vaultAddr,
                String vaultToken,
                String vaultNamespace,
                String vaultK8sRole,
                String vaultK8sAuthMount,
                Path vaultK8sTokenPath,
                String awsRegion,
                String awsAccessKey,
                String awsSecretKey,
                String awsSessionToken,
                String awsEndpoint
        ) {
            this(allowEnvRefs, allowedEnvPrefixes, allowFileRefs, filesBaseDir,
                    vaultAddr, vaultToken, vaultNamespace, vaultK8sRole, vaultK8sAuthMount,
                    vaultK8sTokenPath, awsRegion, awsAccessKey, awsSecretKey, awsSessionToken, awsEndpoint, true);
        }

        /** Backwards-compatible 12-argument constructor without Vault Kubernetes auth fields. */
        public Config(
                boolean allowEnvRefs,
                List<String> allowedEnvPrefixes,
                boolean allowFileRefs,
                Path filesBaseDir,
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
                    Path.of("/var/run/secrets/kubernetes.io/serviceaccount/token"),
                    awsRegion, awsAccessKey, awsSecretKey, awsSessionToken, awsEndpoint, true);
        }

        public boolean isVaultK8sAuthConfigured() { return !vaultAddr.isBlank() && !vaultK8sRole.isBlank(); }
        public boolean isVaultConfigured() { return !vaultAddr.isBlank() && (!vaultToken.isBlank() || !vaultK8sRole.isBlank()); }
        public boolean isAwsSecretsConfigured() { return !awsAccessKey.isBlank() && !awsSecretKey.isBlank(); }
    }

    private final Config config;
    private final Function<String, String> envLookup;
    private final HttpClient http;
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final Object vaultAuthLock = new Object();
    private final DynamicDbCredentialClient dynamicDbClient;
    private volatile String cachedK8sVaultToken;
    private volatile long cachedK8sTokenExpiresAtMs;

    public SecretReferenceResolver(Config config) {
        this(config, System::getenv, HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(8))
                .build());
    }

    public SecretReferenceResolver(Config config, Function<String, String> envLookup, HttpClient http) {
        this(config, envLookup, http, Clock.systemUTC());
    }

    public SecretReferenceResolver(Config config, Function<String, String> envLookup, HttpClient http, Clock clock) {
        this.config = Objects.requireNonNull(config);
        this.envLookup = Objects.requireNonNull(envLookup);
        this.http = Objects.requireNonNull(http);
        this.dynamicDbClient = new DynamicDbCredentialClient(this.config, this.http, this::obtainVaultToken, clock);
    }

    public static boolean isSecretReference(String value) {
        if (value == null) return false;
        String trimmed = value.trim();
        return trimmed.startsWith(PREFIX_ENV)
                || trimmed.startsWith(PREFIX_FILE)
                || trimmed.startsWith(PREFIX_VAULT)
                || trimmed.startsWith(PREFIX_AWS_SM)
                || trimmed.startsWith(PREFIX_RDS_IAM)
                || trimmed.startsWith(PREFIX_VAULT_DB);
    }

    public static boolean isDynamicDbReference(String value) {
        if (value == null) return false;
        String trimmed = value.trim();
        return trimmed.startsWith(PREFIX_RDS_IAM) || trimmed.startsWith(PREFIX_VAULT_DB);
    }

    /**
     * Resolves a dynamic DB credential pair ({@code rds-iam:} or {@code vault-db:}).
     */
    public DynamicDbCredentialClient.DbCredentials resolveDbCredentials(String rawRef) {
        return dynamicDbClient.resolveCredentials(rawRef);
    }

    /**
     * Resolves {@code rawValue} if it starts with a supported secret scheme; otherwise returns it unchanged.
     */
    public String resolve(String rawValue) {
        if (rawValue == null || rawValue.isEmpty()) {
            return rawValue;
        }
        String trimmed = rawValue.trim();
        if (trimmed.startsWith(PREFIX_ENV)) {
            return resolveEnv(trimmed.substring(PREFIX_ENV.length()).trim());
        }
        if (trimmed.startsWith(PREFIX_FILE)) {
            return resolveFile(trimmed.substring(PREFIX_FILE.length()).trim());
        }
        if (trimmed.startsWith(PREFIX_VAULT)) {
            return resolveVault(trimmed.substring(PREFIX_VAULT.length()).trim());
        }
        if (trimmed.startsWith(PREFIX_AWS_SM)) {
            return resolveAwsSecretsManager(trimmed.substring(PREFIX_AWS_SM.length()).trim());
        }
        if (trimmed.startsWith(PREFIX_RDS_IAM) || trimmed.startsWith(PREFIX_VAULT_DB)) {
            return dynamicDbClient.resolveSecretString(trimmed);
        }
        return rawValue;
    }

    private String resolveEnv(String varName) {
        if (!config.allowEnvRefs()) {
            throw new SecurityException("Environment secret references (env:) are disabled on this server.");
        }
        if (varName.isEmpty() || !varName.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            throw new IllegalArgumentException("Invalid env secret reference name.");
        }
        if (!config.allowedEnvPrefixes().isEmpty()) {
            boolean allowed = config.allowedEnvPrefixes().stream().anyMatch(varName::startsWith);
            if (!allowed) {
                throw new SecurityException(
                        "Environment secret '" + varName + "' is not permitted. Allowed prefixes: "
                                + String.join(", ", config.allowedEnvPrefixes()));
            }
        }
        String val = envLookup.apply(varName);
        if (val == null) {
            throw new IllegalArgumentException("Environment secret 'env:" + varName + "' is not set.");
        }
        return val;
    }

    private String resolveFile(String refPath) {
        if (!config.allowFileRefs()) {
            throw new SecurityException("File secret references (file:) are disabled on this server.");
        }
        if (refPath.isEmpty()) {
            throw new IllegalArgumentException("File secret reference path is required.");
        }
        Path base = config.filesBaseDir().toAbsolutePath().normalize();
        Path requested = Path.of(refPath);
        Path candidate = requested.isAbsolute()
                ? requested.normalize()
                : base.resolve(refPath).normalize();
        if (!candidate.startsWith(base)) {
            throw new SecurityException("File secret reference must stay inside configured secrets directory.");
        }
        try {
            if (!Files.isRegularFile(candidate)) {
                throw new IllegalArgumentException("File secret not found: file:" + refPath);
            }
            Path realBase = base.toRealPath();
            Path realFile = candidate.toRealPath();
            if (!realFile.startsWith(realBase)) {
                throw new SecurityException("File secret symlink escapes configured secrets directory.");
            }
            if (Files.size(realFile) > MAX_SECRET_FILE_BYTES) {
                throw new IllegalArgumentException("File secret exceeds maximum size (64 KB).");
            }
            return stripTrailingNewlines(Files.readString(realFile, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("Could not read file secret: " + e.getMessage());
        }
    }

    private String resolveVault(String ref) {
        if (!config.isVaultConfigured()) {
            throw new SecurityException("HashiCorp Vault secret references (vault:) are not configured on this server.");
        }
        if (ref.isEmpty()) {
            throw new IllegalArgumentException("Vault secret path is required (e.g. vault:secret/data/sdg/qa#password).");
        }
        String pathPart = ref;
        String field = "password";
        int hashIdx = ref.indexOf('#');
        if (hashIdx >= 0) {
            pathPart = ref.substring(0, hashIdx).trim();
            String f = ref.substring(hashIdx + 1).trim();
            if (!f.isEmpty()) field = f;
        }
        while (pathPart.startsWith("/")) pathPart = pathPart.substring(1);
        if (pathPart.isEmpty()
                || pathPart.contains("..")
                || pathPart.indexOf('%') >= 0
                || pathPart.indexOf('?') >= 0
                || pathPart.indexOf('\\') >= 0
                || !pathPart.matches("[A-Za-z0-9._/-]+")) {
            throw new IllegalArgumentException("Invalid Vault secret path.");
        }
        if (field.chars().anyMatch(ch -> ch <= 0x1F || ch == 0x7F)) {
            throw new IllegalArgumentException("Invalid Vault secret field name.");
        }

        // Support both KV v2 explicit 'mount/data/path' and shorthand 'mount/path'
        String apiPath = pathPart.contains("/data/") ? pathPart : insertKv2DataSegment(pathPart);
        URI uri = URI.create(config.vaultAddr() + "/v1/" + apiPath);

        try {
            String token = obtainVaultToken(false);
            HttpResponse<String> resp = sendVaultGet(uri, token);
            // If using short-lived K8s ServiceAccount JWT auth and token expired/revoked (403), re-authenticate once
            if (resp.statusCode() == 403 && config.vaultToken().isBlank() && config.isVaultK8sAuthConfigured()) {
                token = obtainVaultToken(true);
                resp = sendVaultGet(uri, token);
            }
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException("Vault returned HTTP " + resp.statusCode() + " for secret reference.");
            }
            JsonNode root = mapper.readTree(resp.body());
            JsonNode data = root.path("data");
            // KV v2 wraps payload in data.data; KV v1 puts keys directly in data
            JsonNode payload = data.has("data") && data.get("data").isObject() ? data.get("data") : data;
            JsonNode valNode = payload.get(field);
            if (valNode == null || valNode.isNull()) {
                throw new IllegalArgumentException("Vault secret did not contain field '" + field + "'.");
            }
            return valNode.asText();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while querying HashiCorp Vault.");
        } catch (IOException e) {
            throw new IllegalStateException("Failed to fetch secret from HashiCorp Vault: " + e.getMessage());
        }
    }

    private HttpResponse<String> sendVaultGet(URI uri, String token) throws IOException, InterruptedException {
        HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(10))
                .header("X-Vault-Token", token)
                .header("Accept", "application/json")
                .GET();
        if (!config.vaultNamespace().isBlank()) {
            req.header("X-Vault-Namespace", config.vaultNamespace());
        }
        return http.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private String obtainVaultToken(boolean forceRefresh) throws IOException, InterruptedException {
        if (!config.vaultToken().isBlank()) {
            return config.vaultToken();
        }
        long now = System.currentTimeMillis();
        if (!forceRefresh && cachedK8sVaultToken != null && now < cachedK8sTokenExpiresAtMs) {
            return cachedK8sVaultToken;
        }
        synchronized (vaultAuthLock) {
            now = System.currentTimeMillis();
            if (!forceRefresh && cachedK8sVaultToken != null && now < cachedK8sTokenExpiresAtMs) {
                return cachedK8sVaultToken;
            }
            Path jwtPath = config.vaultK8sTokenPath();
            if (!Files.isRegularFile(jwtPath)) {
                throw new IllegalStateException("Vault Kubernetes ServiceAccount JWT not found at " + jwtPath);
            }
            String jwt = stripTrailingNewlines(Files.readString(jwtPath, StandardCharsets.UTF_8));
            byte[] body = mapper.writeValueAsBytes(Map.of("role", config.vaultK8sRole(), "jwt", jwt));
            URI loginUri = URI.create(config.vaultAddr() + "/v1/auth/" + config.vaultK8sAuthMount() + "/login");
            HttpRequest.Builder req = HttpRequest.newBuilder(loginUri)
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body));
            if (!config.vaultNamespace().isBlank()) {
                req.header("X-Vault-Namespace", config.vaultNamespace());
            }
            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException("Vault Kubernetes auth login failed with HTTP " + resp.statusCode());
            }
            JsonNode auth = mapper.readTree(resp.body()).path("auth");
            String clientToken = auth.path("client_token").asText("");
            if (clientToken.isBlank()) {
                throw new IllegalStateException("Vault Kubernetes auth response did not include auth.client_token");
            }
            long leaseSecs = auth.path("lease_duration").asLong(300L);
            long ttlMs = Math.max(15_000L, (leaseSecs - 30L) * 1000L);
            cachedK8sVaultToken = clientToken;
            cachedK8sTokenExpiresAtMs = System.currentTimeMillis() + ttlMs;
            return clientToken;
        }
    }

    private String resolveAwsSecretsManager(String ref) {
        if (!config.isAwsSecretsConfigured()) {
            throw new SecurityException("AWS Secrets Manager (aws-sm:) is not configured on this server.");
        }
        if (ref.isEmpty()) {
            throw new IllegalArgumentException("AWS Secrets Manager secret ID is required (e.g. aws-sm:qa/db#password).");
        }
        String secretId = ref;
        String jsonKey = null;
        int hashIdx = ref.indexOf('#');
        if (hashIdx >= 0) {
            secretId = ref.substring(0, hashIdx).trim();
            String k = ref.substring(hashIdx + 1).trim();
            if (!k.isEmpty()) jsonKey = k;
        }
        if (secretId.isEmpty()) {
            throw new IllegalArgumentException("AWS Secrets Manager secret ID is required.");
        }

        String ep = config.awsEndpoint().isBlank()
                ? "https://secretsmanager." + config.awsRegion() + ".amazonaws.com/"
                : config.awsEndpoint() + "/";
        URI uri = URI.create(ep);
        try {
            byte[] payload = mapper.writeValueAsBytes(Map.of("SecretId", secretId));
            AwsSigV4Signer.Credentials creds = new AwsSigV4Signer.Credentials(
                    config.awsAccessKey(), config.awsSecretKey(), config.awsSessionToken()
            );
            Map<String, String> headers = AwsSigV4Signer.signHeaders(
                    "POST",
                    uri,
                    config.awsRegion(),
                    "secretsmanager",
                    creds,
                    payload,
                    Map.of(
                            "Content-Type", "application/x-amz-json-1.1",
                            "X-Amz-Target", "secretsmanager.GetSecretValue"
                    )
            );
            HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(10))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(payload));
            headers.forEach(req::header);

            HttpResponse<String> resp = http.send(req.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IllegalStateException("AWS Secrets Manager returned HTTP " + resp.statusCode() + " for secret reference.");
            }
            JsonNode root = mapper.readTree(resp.body());
            String secretString = root.path("SecretString").asText(null);
            if (secretString == null) {
                throw new IllegalArgumentException("AWS secret does not contain a SecretString value.");
            }
            if (jsonKey == null) {
                return secretString;
            }
            JsonNode secretJson = mapper.readTree(secretString);
            JsonNode fieldNode = secretJson.get(jsonKey);
            if (fieldNode == null || fieldNode.isNull()) {
                throw new IllegalArgumentException("AWS secret JSON did not contain key '" + jsonKey + "'.");
            }
            return fieldNode.asText();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while querying AWS Secrets Manager.");
        } catch (IOException e) {
            throw new IllegalStateException("Failed to fetch secret from AWS Secrets Manager: " + e.getMessage());
        }
    }

    private static String insertKv2DataSegment(String path) {
        int slash = path.indexOf('/');
        if (slash <= 0 || slash == path.length() - 1) return path;
        return path.substring(0, slash) + "/data/" + path.substring(slash + 1);
    }

    private static String stripTrailingNewlines(String s) {
        int end = s.length();
        while (end > 0 && (s.charAt(end - 1) == '\n' || s.charAt(end - 1) == '\r')) {
            end--;
        }
        return s.substring(0, end);
    }

    private static String trimTrailingSlash(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }
}
