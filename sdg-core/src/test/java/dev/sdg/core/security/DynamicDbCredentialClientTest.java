package dev.sdg.core.security;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DynamicDbCredentialClientTest {

    @TempDir
    Path tempDir;

    private HttpServer mockVault;

    @AfterEach
    void tearDown() {
        if (mockVault != null) mockVault.stop(0);
    }

    @Test
    void resolvesRdsIamTokensWithTenMinuteTtlCacheAndSsrfValidation() {
        MutableClock clock = new MutableClock(1_780_000_000_000L);
        SecretReferenceResolver.Config cfg = new SecretReferenceResolver.Config(
                false, List.of(), false, tempDir,
                "", "", "",
                "", "kubernetes", tempDir.resolve("tok"),
                "us-east-1", "AKIAEXAMPLE", "secret-key", "sts-token", "", true
        );
        SecretReferenceResolver resolver = new SecretReferenceResolver(cfg, _ -> null, HttpClient.newHttpClient(), clock);

        String ref = "rds-iam:us-west-2/sdg_app@prod-pg.c99.us-west-2.rds.amazonaws.com:5432";
        assertThat(SecretReferenceResolver.isSecretReference(ref)).isTrue();
        assertThat(SecretReferenceResolver.isDynamicDbReference(ref)).isTrue();

        DynamicDbCredentialClient.DbCredentials c1 = resolver.resolveDbCredentials(ref);
        assertThat(c1.username()).isEqualTo("sdg_app");
        assertThat(c1.password())
                .doesNotStartWith("https://")
                .startsWith("prod-pg.c99.us-west-2.rds.amazonaws.com:5432/?Action=connect&DBUser=sdg_app&")
                .contains("X-Amz-Security-Token=sts-token");

        // Within 10-min TTL, cached token has identical X-Amz-Date
        clock.advanceSeconds(300);
        assertThat(resolver.resolve(ref)).isEqualTo(c1.password());

        // After 10-min TTL, token regenerates with new X-Amz-Date
        clock.advanceSeconds(301);
        String refreshed = resolver.resolve(ref);
        assertThat(refreshed).isNotEqualTo(c1.password());

        // Alternate URI syntax
        String alt = resolver.resolve("rds-iam://mysql-db.example.com:3306/app_ro?region=eu-west-1");
        assertThat(alt).startsWith("mysql-db.example.com:3306/?Action=connect&DBUser=app_ro&")
                .contains("%2Feu-west-1%2Frds-db%2Faws4_request");

        // Cloud metadata SSRF always blocked
        assertThatThrownBy(() -> resolver.resolve("rds-iam:us-east-1/root@169.254.169.254:5432"))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> resolver.resolve("rds-iam:invalid-format"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void resolvesVaultDbCredentialsWith75PercentLeaseCacheMin30SecondsAndSanitizesLogs() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        mockVault = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockVault.createContext("/v1/database/creds/readonly", ex -> {
            assertThat(ex.getRequestHeaders().getFirst("X-Vault-Token")).isEqualTo("hvs.db-token");
            assertThat(ex.getRequestHeaders().getFirst("X-Vault-Namespace")).isEqualTo("ns1");
            int n = calls.incrementAndGet();
            byte[] body = ("{\"lease_id\":\"db/creds/readonly/" + n
                    + "\",\"lease_duration\":100,\"data\":{\"username\":\"v-user-" + n
                    + "\",\"password\":\"v-pass-" + n + "\"}}").getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        mockVault.start();

        MutableClock clock = new MutableClock(1_780_000_000_000L);
        String vaultAddr = "http://127.0.0.1:" + mockVault.getAddress().getPort();
        SecretReferenceResolver.Config cfg = new SecretReferenceResolver.Config(
                false, List.of(), false, tempDir,
                vaultAddr, "hvs.db-token", "ns1",
                "", "kubernetes", tempDir.resolve("tok"),
                "us-east-1", "", "", "", "", true
        );
        SecretReferenceResolver resolver = new SecretReferenceResolver(cfg, _ -> null, HttpClient.newHttpClient(), clock);

        String ref = "vault-db:database/creds/readonly";
        assertThat(SecretReferenceResolver.isSecretReference(ref)).isTrue();
        DynamicDbCredentialClient.DbCredentials first = resolver.resolveDbCredentials(ref);
        assertThat(first.username()).isEqualTo("v-user-1");
        assertThat(first.password()).isEqualTo("v-pass-1");
        assertThat(resolver.resolve(ref + "#username")).isEqualTo("v-user-1");
        assertThat(resolver.resolve(ref)).isEqualTo("v-pass-1");
        assertThat(calls.get()).isEqualTo(1);

        // 75% of 100s = 75s -> still cached at +70s
        clock.advanceSeconds(70);
        assertThat(resolver.resolveDbCredentials(ref).username()).isEqualTo("v-user-1");
        assertThat(calls.get()).isEqualTo(1);

        // Expires after 75s -> fetches v-user-2
        clock.advanceSeconds(10);
        assertThat(resolver.resolveDbCredentials(ref).username()).isEqualTo("v-user-2");
        assertThat(calls.get()).isEqualTo(2);

        // Minimum 30s TTL floor for short leases
        assertThat(DynamicDbCredentialClient.computeVaultCacheTtlMs(10)).isEqualTo(30_000L);
        assertThat(DynamicDbCredentialClient.computeVaultCacheTtlMs(120)).isEqualTo(90_000L);

        // Blocks private vault endpoint when allowPrivateNetworks=false
        SecretReferenceResolver restricted = new SecretReferenceResolver(
                new SecretReferenceResolver.Config(
                        false, List.of(), false, tempDir,
                        vaultAddr, "hvs.db-token", "", "", "kubernetes", tempDir.resolve("tok"),
                        "us-east-1", "", "", "", "", false));
        assertThatThrownBy(() -> restricted.resolve(ref))
                .isInstanceOf(SecurityException.class);

        // Sanitizes rds-iam / vault-db / X-Amz-Signature / X-Vault-Token in error messages
        String dirty = "Failed connecting using rds-iam:us-east-1/u@h:5432 or vault-db:database/creds/ro; "
                + "token=hvs.secret X-Amz-Signature=deadbeef host:5432/?Action=connect&DBUser=u&X-Amz-Signature=abc";
        String clean = JdbcSecurityValidator.sanitizeErrorMessage(dirty);
        assertThat(clean)
                .doesNotContain("us-east-1/u@h:5432")
                .doesNotContain("database/creds/ro")
                .doesNotContain("deadbeef")
                .doesNotContain("hvs.secret")
                .doesNotContain("Action=connect");
    }

    @Test
    void coversVaultDbK8s403RefreshErrorHandlingAndRdsParsingValidation() throws Exception {
        java.nio.file.Files.writeString(tempDir.resolve("sa.jwt"), "k8s-jwt");
        AtomicInteger loginCalls = new AtomicInteger();
        AtomicInteger dbCalls = new AtomicInteger();

        mockVault = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockVault.createContext("/v1/auth/kubernetes/login", ex -> {
            int n = loginCalls.incrementAndGet();
            byte[] body = ("{\"auth\":{\"client_token\":\"hvs.k8s-" + n + "\",\"lease_duration\":120}}")
                    .getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        mockVault.createContext("/v1/db/creds/bad", ex -> {
            ex.sendResponseHeaders(500, -1);
            ex.close();
        });
        mockVault.createContext("/v1/db/creds/missing", ex -> {
            byte[] body = "{\"data\":{}}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        mockVault.createContext("/v1/db/creds/app", ex -> {
            int c = dbCalls.incrementAndGet();
            if (c == 1) {
                ex.sendResponseHeaders(403, -1);
                ex.close();
                return;
            }
            byte[] body = "{\"lease_id\":\"l1\",\"lease_duration\":0,\"data\":{\"username\":\"u1\",\"password\":\"p1\"}}"
                    .getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        mockVault.start();

        String vaultAddr = "http://127.0.0.1:" + mockVault.getAddress().getPort();
        SecretReferenceResolver resolver = new SecretReferenceResolver(new SecretReferenceResolver.Config(
                false, List.of(), false, tempDir,
                vaultAddr, "", "", "sdg-role", "kubernetes", tempDir.resolve("sa.jwt"),
                "us-east-1", "AKIA", "SEC", "", "", true));

        assertThat(resolver.resolve("vault-db:db/creds/app")).isEqualTo("p1");
        assertThat(loginCalls.get()).isEqualTo(2);
        assertThatThrownBy(() -> resolver.resolve("vault-db:db/creds/bad"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> resolver.resolve("vault-db:db/creds/missing"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> resolver.resolve("vault-db:db/../creds/app"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> resolver.resolve("vault-db:db/notcreds/app"))
                .isInstanceOf(IllegalArgumentException.class);

        // IPv6 host + fallback region in rds-iam://
        assertThat(resolver.resolve("rds-iam:us-east-1/u@[::1]:5432"))
                .startsWith("[::1]:5432/?Action=connect&DBUser=u&");
        assertThat(resolver.resolve("rds-iam://pg.example:5432/u"))
                .contains("%2Fus-east-1%2Frds-db%2F");
        assertThatThrownBy(() -> resolver.resolve("rds-iam:us-east-1/u@pg.example"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> resolver.resolve("rds-iam:us-east-1/u@pg.example:notaport"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> resolver.resolve("rds-iam:us-east-1/u@pg.example:99999"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> resolver.resolve("rds-iam:us-east-1@[::1]:5432"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> resolver.resolve("rds-iam:BAD_REGION/u@pg.example:5432"))
                .isInstanceOf(IllegalArgumentException.class);

        // Unconfigured AWS / Vault fail closed, clearCache works, direct client guards scheme
        SecretReferenceResolver emptyResolver = new SecretReferenceResolver(new SecretReferenceResolver.Config(
                false, List.of(), false, tempDir, "", "", "", "us-east-1", "", "", "", ""));
        assertThatThrownBy(() -> emptyResolver.resolve("rds-iam:us-east-1/u@pg.example:5432"))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> emptyResolver.resolve("vault-db:db/creds/app"))
                .isInstanceOf(SecurityException.class);

        DynamicDbCredentialClient directClient = new DynamicDbCredentialClient(
                new SecretReferenceResolver.Config(false, List.of(), false, tempDir,
                        vaultAddr, "tok", "", "us-east-1", "AKIA", "SEC", "", ""),
                HttpClient.newHttpClient(), _ -> "tok", null);
        directClient.clearCache();
        assertThatThrownBy(() -> directClient.resolveSecretString(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> directClient.resolveSecretString("env:FOO")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> directClient.resolveCredentials(" ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> directClient.resolveCredentials("env:FOO")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DynamicDbCredentialClient.parseRdsIamTarget("", "us-east-1"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DynamicDbCredentialClient.parseRdsIamTarget("us-east-1/u@[::1]", "us-east-1"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(DynamicDbCredentialClient.parseRdsIamTarget("//h:5432/u?foo=1&region=ap-south-1", "us-east-1"))
                .isNotNull();
    }

    private static final class MutableClock extends Clock {
        private final AtomicLong millis;

        MutableClock(long initialMillis) {
            this.millis = new AtomicLong(initialMillis);
        }

        void advanceSeconds(long seconds) {
            millis.addAndGet(seconds * 1000L);
        }

        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.ofEpochMilli(millis.get()); }
    }
}
