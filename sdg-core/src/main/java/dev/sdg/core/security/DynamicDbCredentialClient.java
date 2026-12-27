package dev.sdg.core.security;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Resolves dynamic, short-lived database credentials for {@code rds-iam:} (AWS RDS IAM SigV4
 * auth tokens cached for 10 minutes) and {@code vault-db:} (HashiCorp Vault dynamic DB secrets
 * cached for 75% of lease TTL, minimum 30s), with SSRF host validation on every target endpoint.
 */
public final class DynamicDbCredentialClient {

    public static final Duration RDS_IAM_CACHE_TTL = Duration.ofMinutes(10);
    public static final Duration RDS_IAM_TOKEN_LIFETIME = Duration.ofMinutes(15);
    public static final long MIN_VAULT_DB_CACHE_MS = 30_000L;

    public record DbCredentials(String username, String password, String leaseId, Instant expiresAt) {}

    @FunctionalInterface
    public interface VaultTokenProvider {
        String obtainToken(boolean forceRefresh) throws IOException, InterruptedException;
    }

    private record RdsIamTarget(String region, String dbUser, String host, int port) {}

    private record CachedEntry(DbCredentials credentials, long expiresAtMillis) {
        boolean isValid(long nowMillis) {
            return nowMillis < expiresAtMillis;
        }
    }

    private final SecretReferenceResolver.Config config;
    private final HttpClient http;
    private final VaultTokenProvider vaultTokenProvider;
    private final Clock clock;
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final Map<String, CachedEntry> cache = new ConcurrentHashMap<>();
    private final Object fetchLock = new Object();

    public DynamicDbCredentialClient(
            SecretReferenceResolver.Config config,
            HttpClient http,
            VaultTokenProvider vaultTokenProvider,
            Clock clock
    ) {
        this.config = Objects.requireNonNull(config, "config must not be null");
        this.http = Objects.requireNonNull(http, "http must not be null");
        this.vaultTokenProvider = Objects.requireNonNull(vaultTokenProvider, "vaultTokenProvider must not be null");
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    public String resolveSecretString(String rawRef) {
        if (rawRef == null) {
            throw new IllegalArgumentException("Dynamic DB secret reference must not be null.");
        }
        String trimmed = rawRef.trim();
        if (trimmed.startsWith(SecretReferenceResolver.PREFIX_RDS_IAM)) {
            return resolveCredentials(trimmed).password();
        }
        if (trimmed.startsWith(SecretReferenceResolver.PREFIX_VAULT_DB)) {
            int hash = trimmed.indexOf('#');
            String field = hash >= 0 ? trimmed.substring(hash + 1).trim().toLowerCase(Locale.ROOT) : "password";
            DbCredentials creds = resolveCredentials(trimmed);
            return ("username".equals(field) || "user".equals(field)) ? creds.username() : creds.password();
        }
        throw new IllegalArgumentException("Unsupported dynamic DB credential scheme.");
    }

    public DbCredentials resolveCredentials(String rawRef) {
        if (rawRef == null || rawRef.isBlank()) {
            throw new IllegalArgumentException("Dynamic DB secret reference must not be blank.");
        }
        String trimmed = rawRef.trim();
        if (trimmed.startsWith(SecretReferenceResolver.PREFIX_RDS_IAM)) {
            return resolveRdsIam(trimmed.substring(SecretReferenceResolver.PREFIX_RDS_IAM.length()).trim());
        }
        if (trimmed.startsWith(SecretReferenceResolver.PREFIX_VAULT_DB)) {
            int hash = trimmed.indexOf('#');
            String body = hash >= 0 ? trimmed.substring(0, hash).trim() : trimmed;
            return resolveVaultDb(body.substring(SecretReferenceResolver.PREFIX_VAULT_DB.length()).trim());
        }
        throw new IllegalArgumentException("Unsupported dynamic DB credential scheme.");
    }

    public void clearCache() {
        cache.clear();
    }

    private DbCredentials resolveRdsIam(String spec) {
        if (!config.isAwsSecretsConfigured()) {
            throw new SecurityException("AWS credentials are not configured for rds-iam: dynamic DB authentication.");
        }
        RdsIamTarget target = parseRdsIamTarget(spec, config.awsRegion());
        JdbcSecurityValidator.validateHost(target.host(), config.allowPrivateNetworks());

        String cacheKey = "rds|" + target.region() + "|" + target.dbUser() + "|"
                + target.host().toLowerCase(Locale.ROOT) + ":" + target.port() + "|" + config.awsAccessKey();
        long now = clock.millis();
        CachedEntry existing = cache.get(cacheKey);
        if (existing != null && existing.isValid(now)) {
            return existing.credentials();
        }
        synchronized (fetchLock) {
            now = clock.millis();
            existing = cache.get(cacheKey);
            if (existing != null && existing.isValid(now)) {
                return existing.credentials();
            }
            AwsSigV4Signer.Credentials creds = new AwsSigV4Signer.Credentials(
                    config.awsAccessKey(), config.awsSecretKey(), config.awsSessionToken());
            String token = AwsSigV4Signer.presignQuery(
                    target.host(), target.port(), target.region(), target.dbUser(),
                    creds, RDS_IAM_TOKEN_LIFETIME, clock);
            long expiresAtMs = now + RDS_IAM_CACHE_TTL.toMillis();
            DbCredentials result = new DbCredentials(
                    target.dbUser(), token, null, Instant.ofEpochMilli(expiresAtMs));
            cache.put(cacheKey, new CachedEntry(result, expiresAtMs));
            return result;
        }
    }

    private DbCredentials resolveVaultDb(String refPath) {
        if (!config.isVaultConfigured()) {
            throw new SecurityException("HashiCorp Vault dynamic DB credentials (vault-db:) are not configured.");
        }
        String apiPath = validateVaultDbPath(refPath);
        URI vaultUri = URI.create(config.vaultAddr() + "/v1/" + apiPath);
        if (vaultUri.getHost() == null || vaultUri.getHost().isBlank()) {
            throw new IllegalArgumentException("Vault address must specify a valid host.");
        }
        JdbcSecurityValidator.validateHost(vaultUri.getHost(), config.allowPrivateNetworks());

        String cacheKey = "vault-db|" + config.vaultAddr() + "|" + config.vaultNamespace() + "|" + apiPath;
        long now = clock.millis();
        CachedEntry existing = cache.get(cacheKey);
        if (existing != null && existing.isValid(now)) {
            return existing.credentials();
        }
        synchronized (fetchLock) {
            now = clock.millis();
            existing = cache.get(cacheKey);
            if (existing != null && existing.isValid(now)) {
                return existing.credentials();
            }
            try {
                String token = vaultTokenProvider.obtainToken(false);
                HttpResponse<String> resp = sendVaultGet(vaultUri, token);
                if (resp.statusCode() == 403 && config.vaultToken().isBlank() && config.isVaultK8sAuthConfigured()) {
                    token = vaultTokenProvider.obtainToken(true);
                    resp = sendVaultGet(vaultUri, token);
                }
                if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                    throw new IllegalStateException(
                            "Vault returned HTTP " + resp.statusCode() + " for vault-db credential request.");
                }
                JsonNode root = mapper.readTree(resp.body());
                JsonNode data = root.path("data");
                String username = data.path("username").asText("");
                String password = data.path("password").asText("");
                if (username.isBlank() || password.isEmpty()) {
                    throw new IllegalStateException("Vault DB credentials response missing username or password.");
                }
                String leaseId = root.path("lease_id").asText(null);
                long leaseSeconds = root.path("lease_duration").asLong(0L);
                long cacheTtlMs = computeVaultCacheTtlMs(leaseSeconds);
                long expiresAtMs = now + cacheTtlMs;
                DbCredentials result = new DbCredentials(
                        username, password, leaseId, Instant.ofEpochMilli(expiresAtMs));
                cache.put(cacheKey, new CachedEntry(result, expiresAtMs));
                return result;
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while fetching Vault dynamic DB credentials.");
            } catch (IOException e) {
                throw new IllegalStateException("Failed to fetch Vault dynamic DB credentials: " + e.getMessage());
            }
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

    static long computeVaultCacheTtlMs(long leaseSeconds) {
        if (leaseSeconds <= 0L) {
            return MIN_VAULT_DB_CACHE_MS;
        }
        long threeQuartersMs = (leaseSeconds * 1000L * 3L) / 4L;
        return Math.max(MIN_VAULT_DB_CACHE_MS, threeQuartersMs);
    }

    static RdsIamTarget parseRdsIamTarget(String spec, String defaultRegion) {
        if (spec == null || spec.isBlank()) {
            throw new IllegalArgumentException(
                    "Invalid rds-iam reference; expected rds-iam:<region>/<dbUser>@<host>:<port>.");
        }
        if (spec.startsWith("//")) {
            URI parsed = URI.create("https:" + spec);
            String host = parsed.getHost();
            int port = parsed.getPort();
            String rawPath = parsed.getPath() == null ? "" : parsed.getPath();
            String dbUser = rawPath.startsWith("/") ? rawPath.substring(1).trim() : rawPath.trim();
            String region = extractQueryParam(parsed.getRawQuery(), "region");
            if (region == null || region.isBlank()) {
                region = defaultRegion;
            }
            validateRdsFields(region, dbUser, host, port);
            return new RdsIamTarget(region.trim(), dbUser, host.trim(), port);
        }

        int at = spec.lastIndexOf('@');
        if (at <= 0 || at >= spec.length() - 1) {
            throw new IllegalArgumentException(
                    "Invalid rds-iam reference; expected rds-iam:<region>/<dbUser>@<host>:<port>.");
        }
        String left = spec.substring(0, at);
        String right = spec.substring(at + 1);
        int slash = left.indexOf('/');
        if (slash <= 0 || slash >= left.length() - 1) {
            throw new IllegalArgumentException(
                    "Invalid rds-iam reference; expected <region>/<dbUser> before '@'.");
        }
        String region = left.substring(0, slash).trim();
        String dbUser = left.substring(slash + 1).trim();

        String host;
        int port;
        if (right.startsWith("[")) {
            int close = right.indexOf(']');
            if (close <= 1 || close + 2 >= right.length() || right.charAt(close + 1) != ':') {
                throw new IllegalArgumentException("Invalid IPv6 host:port in rds-iam reference.");
            }
            host = right.substring(1, close).trim();
            port = parsePort(right.substring(close + 2).trim());
        } else {
            int colon = right.lastIndexOf(':');
            if (colon <= 0 || colon >= right.length() - 1) {
                throw new IllegalArgumentException("rds-iam reference must include explicit host:port.");
            }
            host = right.substring(0, colon).trim();
            port = parsePort(right.substring(colon + 1).trim());
        }
        validateRdsFields(region, dbUser, host, port);
        return new RdsIamTarget(region, dbUser, host, port);
    }

    private static void validateRdsFields(String region, String dbUser, String host, int port) {
        if (region == null || region.isBlank() || !region.matches("[a-z0-9-]+")) {
            throw new IllegalArgumentException("Invalid AWS region in rds-iam reference.");
        }
        if (dbUser == null || dbUser.isBlank()) {
            throw new IllegalArgumentException("Database username is required in rds-iam reference.");
        }
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("Host is required in rds-iam reference.");
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Port must be between 1 and 65535 in rds-iam reference.");
        }
    }

    private static int parsePort(String raw) {
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid port in rds-iam reference: " + raw, e);
        }
    }

    private static String extractQueryParam(String rawQuery, String key) {
        if (rawQuery == null || rawQuery.isBlank()) {
            return null;
        }
        for (String param : rawQuery.split("&")) {
            int eq = param.indexOf('=');
            if (eq <= 0) continue;
            String k = URLDecoder.decode(param.substring(0, eq), StandardCharsets.UTF_8);
            if (key.equals(k)) {
                return URLDecoder.decode(param.substring(eq + 1), StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private static String validateVaultDbPath(String refPath) {
        String clean = refPath == null ? "" : refPath.trim();
        while (clean.startsWith("/")) {
            clean = clean.substring(1);
        }
        if (clean.isEmpty()
                || clean.contains("..")
                || clean.indexOf('%') >= 0
                || clean.indexOf('?') >= 0
                || clean.indexOf('\\') >= 0
                || !clean.matches("[A-Za-z0-9._/-]+")
                || !clean.contains("/creds/")) {
            throw new IllegalArgumentException(
                    "Invalid Vault dynamic DB path (expected vault-db:<mount>/creds/<role>).");
        }
        return clean;
    }
}
