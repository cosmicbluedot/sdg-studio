package dev.sdg.cli;

import dev.sdg.core.security.DynamicDbCredentialClient;
import dev.sdg.core.security.SecretReferenceResolver;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Resolves CLI passwords and API keys without exposing secrets in process argument lists.
 * Supports {@code --password-stdin}, {@code --password-env}, {@code env:}, {@code file:},
 * {@code vault:}, {@code aws-sm:}, {@code rds-iam:}, and {@code vault-db:} references.
 */
public final class SecretResolver {

    public record ResolvedDbAuth(String username, String password) {}

    private SecretResolver() {}

    public static String resolve(
            String directValue,
            String envVarName,
            boolean readStdin,
            Path projectDir
    ) throws IOException {
        return resolve(directValue, envVarName, readStdin, projectDir, System.in);
    }

    public static String resolve(
            String directValue,
            String envVarName,
            boolean readStdin,
            Path projectDir,
            InputStream stdin
    ) throws IOException {
        if (readStdin) {
            BufferedReader br = new BufferedReader(new InputStreamReader(stdin, StandardCharsets.UTF_8));
            String line = br.readLine();
            return line != null ? stripLineEnding(line) : "";
        }
        if (envVarName != null && !envVarName.isBlank()) {
            String val = lookupVar(envVarName.trim(), projectDir);
            if (val == null) {
                throw new IllegalArgumentException("Environment variable '" + envVarName.trim() + "' is not set.");
            }
            return val;
        }
        if (directValue != null && directValue.startsWith("env:") && directValue.length() > 4) {
            String key = directValue.substring(4).trim();
            String val = lookupVar(key, projectDir);
            if (val == null) {
                throw new IllegalArgumentException("Referenced secret 'env:" + key + "' is not set in environment or .env.");
            }
            return val;
        }
        if (SecretReferenceResolver.isSecretReference(directValue)) {
            return createReferenceResolver().resolve(directValue);
        }
        return directValue;
    }

    /**
     * Resolves a CLI DB username/password pair, supporting dynamic {@code rds-iam:} and
     * {@code vault-db:} references that supply both username and short-lived password/token.
     */
    public static ResolvedDbAuth resolveDbAuth(
            String explicitUser,
            String directPassword,
            String passwordEnvVar,
            Path projectDir
    ) throws IOException {
        String user = SecretReferenceResolver.isSecretReference(explicitUser)
                ? createReferenceResolver().resolve(explicitUser)
                : explicitUser;
        if ((passwordEnvVar == null || passwordEnvVar.isBlank())
                && SecretReferenceResolver.isDynamicDbReference(directPassword)) {
            DynamicDbCredentialClient.DbCredentials creds =
                    createReferenceResolver().resolveDbCredentials(directPassword);
            String effectiveUser = (user == null || user.isBlank()) ? creds.username() : user;
            return new ResolvedDbAuth(effectiveUser, creds.password());
        }
        String pass = resolve(directPassword, passwordEnvVar, false, projectDir);
        return new ResolvedDbAuth(user, pass);
    }

    static SecretReferenceResolver createReferenceResolver() {
        boolean allowPrivate = Boolean.parseBoolean(
                System.getenv().getOrDefault("SDG_ALLOW_PRIVATE_JDBC_HOSTS", "true"));
        return new SecretReferenceResolver(new SecretReferenceResolver.Config(
                true,
                List.of(),
                true,
                Path.of(System.getenv().getOrDefault("SDG_SECRET_FILES_DIR", "/run/secrets")),
                System.getenv().getOrDefault("SDG_VAULT_ADDR", ""),
                System.getenv().getOrDefault("SDG_VAULT_TOKEN", ""),
                System.getenv().getOrDefault("SDG_VAULT_NAMESPACE", ""),
                System.getenv().getOrDefault("SDG_VAULT_K8S_ROLE", ""),
                System.getenv().getOrDefault("SDG_VAULT_K8S_AUTH_MOUNT", "kubernetes"),
                Path.of(System.getenv().getOrDefault(
                        "SDG_VAULT_K8S_TOKEN_PATH", "/var/run/secrets/kubernetes.io/serviceaccount/token")),
                System.getenv().getOrDefault("SDG_AWS_SECRETS_REGION", System.getenv().getOrDefault("AWS_REGION", "us-east-1")),
                System.getenv().getOrDefault("SDG_AWS_SECRETS_ACCESS_KEY", System.getenv().getOrDefault("AWS_ACCESS_KEY_ID", "")),
                System.getenv().getOrDefault("SDG_AWS_SECRETS_SECRET_KEY", System.getenv().getOrDefault("AWS_SECRET_ACCESS_KEY", "")),
                System.getenv().getOrDefault("SDG_AWS_SECRETS_SESSION_TOKEN", System.getenv().getOrDefault("AWS_SESSION_TOKEN", "")),
                System.getenv().getOrDefault("SDG_AWS_SECRETS_ENDPOINT", ""),
                allowPrivate
        ));
    }

    public static String lookupVar(String key, Path projectDir) {
        if (key == null || key.isBlank()) return null;
        String env = System.getenv(key);
        if (env != null) return env;
        if (projectDir != null) {
            String fromProj = readDotEnv(projectDir.resolve(".env")).get(key);
            if (fromProj != null) return fromProj;
        }
        return readDotEnv(Path.of(".env")).get(key);
    }

    static Map<String, String> readDotEnv(Path dotEnvPath) {
        Map<String, String> map = new LinkedHashMap<>();
        if (dotEnvPath == null || !Files.isRegularFile(dotEnvPath)) return map;
        try {
            for (String rawLine : Files.readAllLines(dotEnvPath, StandardCharsets.UTF_8)) {
                String line = rawLine.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                if (line.startsWith("export ")) line = line.substring(7).trim();
                int eq = line.indexOf('=');
                if (eq <= 0) continue;
                String k = line.substring(0, eq).trim();
                String v = line.substring(eq + 1).trim();
                if ((v.startsWith("\"") && v.endsWith("\"") && v.length() >= 2)
                        || (v.startsWith("'") && v.endsWith("'") && v.length() >= 2)) {
                    v = v.substring(1, v.length() - 1);
                }
                map.put(k, v);
            }
        } catch (IOException ignored) {
            // ignore unreadable .env
        }
        return map;
    }

    private static String stripLineEnding(String s) {
        int end = s.length();
        while (end > 0 && (s.charAt(end - 1) == '\n' || s.charAt(end - 1) == '\r')) {
            end--;
        }
        return s.substring(0, end);
    }
}
