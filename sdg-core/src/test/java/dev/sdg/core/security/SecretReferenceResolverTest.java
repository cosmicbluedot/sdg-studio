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
}
