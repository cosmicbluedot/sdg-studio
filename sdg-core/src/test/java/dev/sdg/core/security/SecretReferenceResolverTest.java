package dev.sdg.core.security;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SecretReferenceResolverTest {

    @TempDir
    Path tempDir;

    private HttpServer mockServer;

    @AfterEach
    void tearDown() {
        if (mockServer != null) mockServer.stop(0);
    }

    @Test
    void resolvesAllowedEnvRefsAndBlocksDisallowedServerSecrets() {
        Map<String, String> fakeEnv = Map.of(
                "SDG_DB_QA_PASS", "super-qa-pass",
                "SDG_OIDC_CLIENT_SECRET", "top-secret-oidc"
        );
        SecretReferenceResolver resolver = new SecretReferenceResolver(
                new SecretReferenceResolver.Config(
                        true, List.of("SDG_SECRET_", "SDG_DB_"),
                        false, tempDir, "", "", "", "us-east-1", "", "", "", ""
                ),
                fakeEnv::get,
                HttpClient.newHttpClient()
        );

        assertThat(resolver.resolve("plain-literal")).isEqualTo("plain-literal");
        assertThat(resolver.resolve("env:SDG_DB_QA_PASS")).isEqualTo("super-qa-pass");
        assertThatThrownBy(() -> resolver.resolve("env:SDG_OIDC_CLIENT_SECRET"))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Allowed prefixes");
    }

    @Test
    void resolvesK8sFileSecretsAndBlocksPathTraversal() throws IOException {
        Path secretsDir = Files.createDirectories(tempDir.resolve("secrets"));
        Files.writeString(secretsDir.resolve("qa_pg_pass"), "mounted-csi-secret\n");
        Files.writeString(tempDir.resolve("outside.txt"), "forbidden");

        SecretReferenceResolver resolver = new SecretReferenceResolver(
                new SecretReferenceResolver.Config(
                        false, List.of(),
                        true, secretsDir, "", "", "", "us-east-1", "", "", "", ""
                )
        );

        assertThat(resolver.resolve("file:qa_pg_pass")).isEqualTo("mounted-csi-secret");
        assertThatThrownBy(() -> resolver.resolve("file:../outside.txt"))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("configured secrets directory");
    }

    @Test
    void resolvesHashiCorpVaultKv2AndAwsSecretsManagerViaHttp() throws IOException {
        mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockServer.createContext("/v1/secret/data/sdg/qa-pg", exchange -> {
            assertThat(exchange.getRequestHeaders().getFirst("X-Vault-Token")).isEqualTo("hvs.test-token");
            assertThat(exchange.getRequestHeaders().getFirst("X-Vault-Namespace")).isEqualTo("finops");
            byte[] body = "{\"data\":{\"data\":{\"password\":\"vault-db-pass\",\"user\":\"qa\"}}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        mockServer.createContext("/", exchange -> {
            assertThat(exchange.getRequestHeaders().getFirst("X-Amz-Target")).isEqualTo("secretsmanager.GetSecretValue");
            assertThat(exchange.getRequestHeaders().getFirst("Authorization")).startsWith("AWS4-HMAC-SHA256 Credential=AKIASECRETS/");
            byte[] body = "{\"SecretString\":\"{\\\"password\\\":\\\"aws-sm-pass\\\"}\"}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        mockServer.start();

        String baseUrl = "http://127.0.0.1:" + mockServer.getAddress().getPort();
        SecretReferenceResolver resolver = new SecretReferenceResolver(
                new SecretReferenceResolver.Config(
                        true, List.of("SDG_DB_"),
                        true, tempDir,
                        baseUrl, "hvs.test-token", "finops",
                        "us-east-1", "AKIASECRETS", "AWSSECRET", "", baseUrl
                )
        );

        assertThat(resolver.resolve("vault:secret/sdg/qa-pg#password")).isEqualTo("vault-db-pass");
        assertThat(resolver.resolve("vault:secret/data/sdg/qa-pg#user")).isEqualTo("qa");
        assertThat(resolver.resolve("aws-sm:prod/qa-db#password")).isEqualTo("aws-sm-pass");
    }

    @Test
    void authenticatesToVaultUsingKubernetesServiceAccountJwtAndRefreshesOn403() throws IOException {
        Path saJwt = tempDir.resolve("sa-token");
        Files.writeString(saJwt, "eyJhbGciOiJSUzI1NiJ9.mock-k8s-sa-jwt\n");

        java.util.concurrent.atomic.AtomicInteger loginCalls = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger secretCalls = new java.util.concurrent.atomic.AtomicInteger();

        mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockServer.createContext("/v1/auth/kubernetes/login", exchange -> {
            int n = loginCalls.incrementAndGet();
            String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(reqBody).contains("\"role\":\"sdg-studio\"").contains("mock-k8s-sa-jwt");
            byte[] body = ("{\"auth\":{\"client_token\":\"hvs.k8s-token-" + n + "\",\"lease_duration\":3600}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        mockServer.createContext("/v1/secret/data/sdg/prod-db", exchange -> {
            int call = secretCalls.incrementAndGet();
            String tok = exchange.getRequestHeaders().getFirst("X-Vault-Token");
            // Simulate token revocation on 2nd read to verify transparent re-login
            if (call == 2 && "hvs.k8s-token-1".equals(tok)) {
                exchange.sendResponseHeaders(403, -1);
                exchange.close();
                return;
            }
            byte[] body = ("{\"data\":{\"data\":{\"password\":\"pass-from-" + tok + "\"}}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        mockServer.start();

        String baseUrl = "http://127.0.0.1:" + mockServer.getAddress().getPort();
        SecretReferenceResolver resolver = new SecretReferenceResolver(
                new SecretReferenceResolver.Config(
                        false, List.of(), false, tempDir,
                        baseUrl, "", "", "sdg-studio", "kubernetes", saJwt,
                        "us-east-1", "", "", "", ""
                )
        );

        assertThat(resolver.resolve("vault:secret/sdg/prod-db#password")).isEqualTo("pass-from-hvs.k8s-token-1");
        assertThat(loginCalls.get()).isEqualTo(1);
        // Second read gets 403 with cached token-1, transparently re-authenticates to token-2 and succeeds
        assertThat(resolver.resolve("vault:secret/sdg/prod-db#password")).isEqualTo("pass-from-hvs.k8s-token-2");
        assertThat(loginCalls.get()).isEqualTo(2);
    }

    @Test
    void rejectsEncodedTraversalAndQueryInjectionInVaultPaths() {
        SecretReferenceResolver resolver = new SecretReferenceResolver(
                new SecretReferenceResolver.Config(
                        false, List.of(), false, tempDir,
                        "http://127.0.0.1:8200", "hvs.test-token", "",
                        "us-east-1", "", "", "", ""
                )
        );

        assertThatThrownBy(() -> resolver.resolve("vault:secret/%2e%2e/sys/mounts#password"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid Vault secret path");
        assertThatThrownBy(() -> resolver.resolve("vault:secret/sdg/qa?list=true#password"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid Vault secret path");
        assertThatThrownBy(() -> resolver.resolve("vault:secret\\sdg\\qa#password"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid Vault secret path");
        assertThatThrownBy(() -> resolver.resolve("vault:secret/sdg/qa#pass\nword"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid Vault secret field name");
    }
}
