package dev.sdg.core.security;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SecurityValidatorsBehaviorTest {

    @TempDir
    Path tempDir;

    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    private static SecretCipher validTestCipher() {
        byte[] key32 = new byte[32];
        for (int i = 0; i < 32; i++) {
            key32[i] = (byte) (i + 7);
        }
        return SecretCipher.fromKeyMaterial("base64:" + Base64.getEncoder().encodeToString(key32));
    }

    private String startVaultMockServer(AtomicInteger loginMode, AtomicInteger loginCalls) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/auth/kubernetes/login", ex -> {
            loginCalls.incrementAndGet();
            int mode = loginMode.get();
            if (mode == 1) {
                ex.sendResponseHeaders(500, -1);
            } else if (mode == 2) {
                byte[] b = "{\"auth\":{}}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, b.length);
                ex.getResponseBody().write(b);
            } else {
                byte[] b = "{\"auth\":{\"client_token\":\"hvs.cached-tok\",\"lease_duration\":600}}"
                        .getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, b.length);
                ex.getResponseBody().write(b);
            }
            ex.close();
        });
        server.createContext("/v1/secret/data/kv1", ex -> {
            byte[] b = "{\"data\":{\"password\":\"kv1-pass\"}}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.createContext("/v1/secret/data/nonobj", ex -> {
            byte[] b = "{\"data\":{\"data\":\"scalar\",\"password\":\"flat-pass\"}}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.createContext("/v1/secret/data/nullfield", ex -> {
            byte[] b = "{\"data\":{\"data\":{\"password\":null}}}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.createContext("/v1/secret/data/missingfield", ex -> {
            byte[] b = "{\"data\":{\"data\":{\"other\":\"x\"}}}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.createContext("/v1/secret/data/badjson", ex -> {
            byte[] b = "{not-valid-json".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.createContext("/v1/secret/data/err404", ex -> {
            ex.sendResponseHeaders(404, -1);
            ex.close();
        });
        server.createContext("/v1/secret/data/err403", ex -> {
            ex.sendResponseHeaders(403, -1);
            ex.close();
        });
        server.createContext("/v1/singlemount", ex -> {
            byte[] b = "{\"data\":{\"password\":\"single-pass\"}}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private String startAwsSecretsMockServer(AtomicInteger awsMode) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            switch (awsMode.get()) {
                case 0 -> {
                    byte[] b = "{\"SecretString\":\"raw-plain-secret\"}".getBytes(StandardCharsets.UTF_8);
                    ex.sendResponseHeaders(200, b.length);
                    ex.getResponseBody().write(b);
                }
                case 1 -> ex.sendResponseHeaders(500, -1);
                case 2 -> {
                    byte[] b = "{\"Name\":\"binary-only\"}".getBytes(StandardCharsets.UTF_8);
                    ex.sendResponseHeaders(200, b.length);
                    ex.getResponseBody().write(b);
                }
                case 3 -> {
                    byte[] b = "{\"SecretString\":\"{\\\"other\\\":\\\"v\\\"}\"}".getBytes(StandardCharsets.UTF_8);
                    ex.sendResponseHeaders(200, b.length);
                    ex.getResponseBody().write(b);
                }
                case 4 -> {
                    byte[] b = "{\"SecretString\":\"{\\\"password\\\":null}\"}".getBytes(StandardCharsets.UTF_8);
                    ex.sendResponseHeaders(200, b.length);
                    ex.getResponseBody().write(b);
                }
                default -> {
                    byte[] b = "<<<not-json>>>".getBytes(StandardCharsets.UTF_8);
                    ex.sendResponseHeaders(200, b.length);
                    ex.getResponseBody().write(b);
                }
            }
            ex.close();
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    // ---------------------------------------------------------------------
    // JdbcSecurityValidator
    // ---------------------------------------------------------------------

    @Test
    void togglesDefaultAllowPrivateNetworksForJdbcValidation() {
        boolean original = JdbcSecurityValidator.isDefaultAllowPrivateNetworks();
        try {
            JdbcSecurityValidator.setDefaultAllowPrivateNetworks(false);
            assertThat(JdbcSecurityValidator.isDefaultAllowPrivateNetworks()).isFalse();
            assertThatThrownBy(() -> JdbcSecurityValidator.validateJdbcUrl("jdbc:postgresql://127.0.0.1:5432/app"))
                    .isInstanceOf(SecurityException.class);

            JdbcSecurityValidator.setDefaultAllowPrivateNetworks(true);
            assertThat(JdbcSecurityValidator.isDefaultAllowPrivateNetworks()).isTrue();
            assertThatCode(() -> JdbcSecurityValidator.validateJdbcUrl("jdbc:postgresql://127.0.0.1:5432/app"))
                    .doesNotThrowAnyException();
        } finally {
            JdbcSecurityValidator.setDefaultAllowPrivateNetworks(original);
        }
    }

    @Test
    void rejectsBlankOversizedAndControlCharJdbcUrlsWhileAllowingMalformedPercentEscapes() {
        assertThatThrownBy(() -> JdbcSecurityValidator.validateJdbcUrl(null, true))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("must not be blank");
        assertThatThrownBy(() -> JdbcSecurityValidator.validateJdbcUrl("   ", true))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("must not be blank");

        String oversized = "jdbc:postgresql://db.example:5432/app?" + "a".repeat(2050);
        assertThatThrownBy(() -> JdbcSecurityValidator.validateJdbcUrl(oversized, true))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("maximum allowed length");

        assertThatThrownBy(() -> JdbcSecurityValidator.validateJdbcUrl("jdbc:postgresql://db.example:5432/app\u007F", true))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("control characters");
        assertThatCode(() -> JdbcSecurityValidator.validateJdbcUrl(
                "jdbc:postgresql://db.example:5432/app?a=%ZZ&b=%1Z&c=%", true))
                .doesNotThrowAnyException();
    }

    @Test
    void extractsHostsFromOracleTnsAndThinJdbcUrls() {
        assertThat(JdbcSecurityValidator.extractHosts(
                "jdbc:oracle:thin:@(DESCRIPTION=(ADDRESS=(PROTOCOL=TCP)(HOST=ora-a.example)(PORT=1521))(ADDRESS=(HOST=ora-b.example)(PORT=1521)))"))
                .containsExactly("ora-a.example", "ora-b.example");
        assertThat(JdbcSecurityValidator.extractHosts(
                "jdbc:oracle:thin:@scott/tiger@ora-c.example:1521:ORCL"))
                .containsExactly("ora-c.example");
        assertThat(JdbcSecurityValidator.extractHosts(
                "jdbc:oracle:thin:@[2001:db8::1]:1521/ORCL"))
                .containsExactly("2001:db8::1");
        assertThat(JdbcSecurityValidator.extractHosts("jdbc:oracle:oci:@MY_TNS_ALIAS"))
                .isEmpty();
        assertThat(JdbcSecurityValidator.extractHosts("jdbc:oracle:thin:@(DESCRIPTION=(HOST=))"))
                .isEmpty();
    }

    @Test
    void extractsHostsAcrossQuerySemicolonCommaAndBracketDelimiters() {
        assertThat(JdbcSecurityValidator.extractHosts("jdbc:postgresql://pg.example:5432?sslmode=require"))
                .containsExactly("pg.example");
        assertThat(JdbcSecurityValidator.extractHosts("jdbc:sqlserver://ms.example:1433;databaseName=app"))
                .containsExactly("ms.example");
        assertThat(JdbcSecurityValidator.extractHosts("jdbc:postgresql://pg-only.example:5432"))
                .containsExactly("pg-only.example");
        assertThat(JdbcSecurityValidator.extractHosts("jdbc:postgresql://,h1.example,,h2.example/db"))
                .containsExactly("h1.example", "h2.example");
        assertThat(JdbcSecurityValidator.extractHosts("jdbc:postgresql://[::1/db"))
                .containsExactly("::1");
        assertThat(JdbcSecurityValidator.extractHosts("jdbc:postgresql://[]/db"))
                .containsExactly("]");
    }

    @Test
    void ignoresBlankAndDotOnlyHostsAndBlocksTrailingDotMetadataHost() {
        assertThatCode(() -> JdbcSecurityValidator.validateHost(null, false)).doesNotThrowAnyException();
        assertThatCode(() -> JdbcSecurityValidator.validateHost("   ", false)).doesNotThrowAnyException();
        assertThatCode(() -> JdbcSecurityValidator.validateHost("...", false)).doesNotThrowAnyException();

        assertThatThrownBy(() -> JdbcSecurityValidator.validateHost("metadata.google.internal..", true))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("blocked cloud metadata");
    }

    @Test
    void blocksIpv6CloudMetadataAddressesWhileAllowingNearMissPrivateIpv6() {
        assertThatThrownBy(() -> JdbcSecurityValidator.validateHost("fd00:0ec2::254", true))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("blocked cloud metadata");

        String[] nearMetadataIpv6 = {
                "fe00:0ec2::254",
                "fd01:0ec2::254",
                "fd00:0fc2::254",
                "fd00:0ec3::254",
                "fd00:0ec2:0100::254",
                "fd00:0ec2:0001::254",
                "fd00:0ec2:0:0100::254",
                "fd00:0ec2:0:0001::254",
                "fd00:0ec2:0:0:0100::254",
                "fd00:0ec2:0:0:0001::254",
                "fd00:0ec2:0:0:0:0100::254",
                "fd00:0ec2:0:0:0:0001::254",
                "fd00:0ec2:0:0:0:0:0100:0254",
                "fd00:0ec2:0:0:0:0:0001:0254",
                "fd00:0ec2::0354",
                "fd00:0ec2::0255"
        };
        for (String ipv6 : nearMetadataIpv6) {
            assertThatCode(() -> JdbcSecurityValidator.validateHost(ipv6, true))
                    .as("Expected non-metadata IPv6 %s allowed when private=true", ipv6)
                    .doesNotThrowAnyException();
        }
    }

    @Test
    void blocksPrivateLinkLocalMulticastAndCgnatRangesWhileAllowingPublicAndUnresolvedHosts() {
        assertThatThrownBy(() -> JdbcSecurityValidator.validateHost("db.localhost", false))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> JdbcSecurityValidator.validateHost("printer.local", false))
                .isInstanceOf(SecurityException.class);

        assertThatThrownBy(() -> JdbcSecurityValidator.validateHost("169.254.1.1", false))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> JdbcSecurityValidator.validateHost("224.0.0.1", false))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> JdbcSecurityValidator.validateHost("0.1.2.3", false))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> JdbcSecurityValidator.validateHost("100.127.255.254", false))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> JdbcSecurityValidator.validateHost("fe80::1", false))
                .isInstanceOf(SecurityException.class);

        assertThatCode(() -> JdbcSecurityValidator.validateHost("100.63.0.1", false)).doesNotThrowAnyException();
        assertThatCode(() -> JdbcSecurityValidator.validateHost("100.128.0.1", false)).doesNotThrowAnyException();
        assertThatCode(() -> JdbcSecurityValidator.validateHost("2001:4860:4860::8888", false)).doesNotThrowAnyException();

        assertThatCode(() -> JdbcSecurityValidator.validateHost("9999999999", false)).doesNotThrowAnyException();
        assertThatCode(() -> JdbcSecurityValidator.validateHost("nonexistent.sdg.invalid", false))
                .doesNotThrowAnyException();
    }

    @Test
    void enforcesDistinctSourceAndTargetAcrossPostgresSqlServerAndDb2() {
        assertThatCode(() -> JdbcSecurityValidator.assertDistinctSourceAndTarget(
                "jdbc:postgresql://db:5432/app", "jdbc:postgresql://db:5432/app", true))
                .doesNotThrowAnyException();
        assertThatCode(() -> JdbcSecurityValidator.assertDistinctSourceAndTarget(
                null, "jdbc:postgresql://db:5432/app", false))
                .doesNotThrowAnyException();
        assertThatCode(() -> JdbcSecurityValidator.assertDistinctSourceAndTarget(
                "jdbc:postgresql://db:5432/app", null, false))
                .doesNotThrowAnyException();
        assertThatCode(() -> JdbcSecurityValidator.assertDistinctSourceAndTarget("   ", "   ", false))
                .doesNotThrowAnyException();

        assertThatThrownBy(() -> JdbcSecurityValidator.assertDistinctSourceAndTarget(
                "jdbc:postgresql://pg.local:5432/app/?sslmode=require",
                "jdbc:postgresql://PG.LOCAL:5432/APP",
                false))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("exact same database");

        assertThatThrownBy(() -> JdbcSecurityValidator.assertDistinctSourceAndTarget(
                "jdbc:sqlserver://ms.local:1433;encrypt=true;databaseName=SalesDb",
                "jdbc:sqlserver://ms.local:1433;database=salesdb;trustServerCertificate=true",
                false))
                .isInstanceOf(SecurityException.class);
        assertThatCode(() -> JdbcSecurityValidator.assertDistinctSourceAndTarget(
                "jdbc:sqlserver://ms.local:1433;databaseName=SalesProd",
                "jdbc:sqlserver://ms.local:1433;databaseName=SalesQa",
                false))
                .doesNotThrowAnyException();

        assertThatThrownBy(() -> JdbcSecurityValidator.assertDistinctSourceAndTarget(
                "jdbc:db2://db2.local:50000/SAMPLE:currentSchema=CORE;",
                "jdbc:db2://db2.local:50000/SAMPLE",
                false))
                .isInstanceOf(SecurityException.class);
        assertThatCode(() -> JdbcSecurityValidator.assertDistinctSourceAndTarget(
                "jdbc:db2://db2.local:50000/PRODDB;trace=0",
                "jdbc:db2://db2.local:50000/QADB",
                false))
                .doesNotThrowAnyException();
    }

    @Test
    void redactsJdbcUrlsAndSanitizesSecretsInErrorMessages() {
        assertThat(JdbcSecurityValidator.redactJdbcUrl(null)).isEmpty();
        assertThat(JdbcSecurityValidator.sanitizeErrorMessage(null)).isEqualTo("Unexpected error");

        String sanitized = JdbcSecurityValidator.sanitizeErrorMessage(
                "Auth failed for jdbc:postgresql://admin:Sup3rS3cret@db:5432/app?password=abc; token: tok123, secret=mysec, pwd=p1");
        assertThat(sanitized)
                .doesNotContain("Sup3rS3cret")
                .doesNotContain("abc")
                .doesNotContain("tok123")
                .doesNotContain("mysec")
                .doesNotContain("p1")
                .contains("***");
    }

    // ---------------------------------------------------------------------
    // SecretCipher
    // ---------------------------------------------------------------------

    @Test
    void secretCipherValidatesKeyMaterialAndDetectsEncryptedPrefix() {
        assertThat(SecretCipher.fromKeyMaterial(null).isEnabled()).isFalse();
        assertThat(SecretCipher.fromKeyMaterial("   ").isEnabled()).isFalse();
        assertThat(SecretCipher.isEncrypted(null)).isFalse();
        assertThat(SecretCipher.isEncrypted("plain")).isFalse();

        String shortB64 = "base64:" + Base64.getEncoder().encodeToString(new byte[16]);
        assertThatThrownBy(() -> SecretCipher.fromKeyMaterial(shortB64))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("32 bytes");

        assertThat(validTestCipher().isEnabled()).isTrue();
    }

    @Test
    void secretCipherRoundTripsWithNullOrEmptyAadPreservesIdempotencyAndRejectsMalformedPayload() {
        SecretCipher cipher = validTestCipher();

        assertThat(cipher.encrypt(null, "aad")).isNull();
        assertThat(cipher.encrypt("", "aad")).isEmpty();
        assertThat(SecretCipher.noop().encrypt("clear", "aad")).isEqualTo("clear");
        assertThat(cipher.decrypt(null, "aad")).isNull();
        assertThat(cipher.decrypt("legacy-plain", "aad")).isEqualTo("legacy-plain");

        String ctNullAad = cipher.encrypt("webhook-secret-1", null);
        assertThat(SecretCipher.isEncrypted(ctNullAad)).isTrue();
        assertThat(cipher.encrypt(ctNullAad, null)).isEqualTo(ctNullAad);
        assertThat(cipher.decrypt(ctNullAad, null)).isEqualTo("webhook-secret-1");
        assertThat(cipher.decrypt(ctNullAad, "")).isEqualTo("webhook-secret-1");

        String ctEmptyAad = cipher.encrypt("webhook-secret-2", "");
        assertThat(cipher.decrypt(ctEmptyAad, "")).isEqualTo("webhook-secret-2");

        String malformed = SecretCipher.PREFIX_V1 + Base64.getEncoder().encodeToString(new byte[28]);
        assertThatThrownBy(() -> cipher.decrypt(malformed, "aad"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Malformed encrypted secret");
    }

    // ---------------------------------------------------------------------
    // SecretReferenceResolver
    // ---------------------------------------------------------------------

    @Test
    void normalizesSecretResolverConfigDefaultsAndTrailingSlashes() {
        SecretReferenceResolver.Config allNulls = new SecretReferenceResolver.Config(
                false, null, false, null,
                null, null, null, null, null, null,
                null, null, null, null, null
        );
        assertThat(allNulls.allowedEnvPrefixes()).isEmpty();
        assertThat(allNulls.filesBaseDir()).isEqualTo(Path.of("/run/secrets"));
        assertThat(allNulls.vaultK8sAuthMount()).isEqualTo("kubernetes");
        assertThat(allNulls.awsRegion()).isEqualTo("us-east-1");
        assertThat(allNulls.isVaultK8sAuthConfigured()).isFalse();
        assertThat(allNulls.isVaultConfigured()).isFalse();
        assertThat(allNulls.isAwsSecretsConfigured()).isFalse();

        SecretReferenceResolver.Config trimmed = new SecretReferenceResolver.Config(
                true, List.of("SDG_"), true, tempDir,
                "http://127.0.0.1:8200/", "  ", "ns1", "role-a", "/k8s-prod/", tempDir.resolve("jwt"),
                "eu-west-1", "AKIA", "", "sess", "http://127.0.0.1:4566/"
        );
        assertThat(trimmed.vaultAddr()).isEqualTo("http://127.0.0.1:8200");
        assertThat(trimmed.vaultK8sAuthMount()).isEqualTo("k8s-prod");
        assertThat(trimmed.awsEndpoint()).isEqualTo("http://127.0.0.1:4566");
        assertThat(trimmed.isVaultK8sAuthConfigured()).isTrue();
        assertThat(trimmed.isVaultConfigured()).isTrue();
        assertThat(trimmed.isAwsSecretsConfigured()).isFalse();

        SecretReferenceResolver.Config vaultAddrOnly = new SecretReferenceResolver.Config(
                false, List.of(), false, tempDir,
                "http://127.0.0.1:8200", "", "", "", "   ", null,
                "  ", "", "SECRET", "", ""
        );
        assertThat(vaultAddrOnly.isVaultK8sAuthConfigured()).isFalse();
        assertThat(vaultAddrOnly.isVaultConfigured()).isFalse();
        assertThat(vaultAddrOnly.isAwsSecretsConfigured()).isFalse();
        assertThat(vaultAddrOnly.vaultK8sAuthMount()).isEqualTo("kubernetes");
        assertThat(vaultAddrOnly.awsRegion()).isEqualTo("us-east-1");
    }

    @Test
    void detectsSupportedSecretReferencePrefixes() {
        assertThat(SecretReferenceResolver.isSecretReference(null)).isFalse();
        assertThat(SecretReferenceResolver.isSecretReference("literal")).isFalse();
        assertThat(SecretReferenceResolver.isSecretReference(" env:MY_VAR ")).isTrue();
        assertThat(SecretReferenceResolver.isSecretReference("file:db_pass")).isTrue();
        assertThat(SecretReferenceResolver.isSecretReference("vault:secret/a#p")).isTrue();
        assertThat(SecretReferenceResolver.isSecretReference("aws-sm:prod/db")).isTrue();
    }

    @Test
    void rejectsDisabledSecretProvidersAndPassesThroughNullOrEmptyValues() {
        SecretReferenceResolver disabled = new SecretReferenceResolver(
                new SecretReferenceResolver.Config(
                        false, List.of(), false, tempDir,
                        "", "", "", "us-east-1", "", "", "", ""
                ),
                k -> null,
                HttpClient.newHttpClient()
        );

        assertThat(disabled.resolve(null)).isNull();
        assertThat(disabled.resolve("")).isEmpty();
        assertThatThrownBy(() -> disabled.resolve("env:ANY_VAR")).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> disabled.resolve("file:db_pass")).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> disabled.resolve("vault:secret/a#p")).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> disabled.resolve("aws-sm:prod/db")).isInstanceOf(SecurityException.class);
    }

    @Test
    void resolvesEnvVariablesAndRejectsInvalidOrUnsetEnvNames() {
        SecretReferenceResolver enabled = new SecretReferenceResolver(
                new SecretReferenceResolver.Config(
                        true, List.of(), true, tempDir,
                        "", "", "", "us-east-1", "", "", "", ""
                ),
                Map.of("ANY_ALLOWED_VAR", "val123")::get,
                HttpClient.newHttpClient()
        );

        assertThat(enabled.resolve("env:ANY_ALLOWED_VAR")).isEqualTo("val123");
        assertThatThrownBy(() -> enabled.resolve("env:")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> enabled.resolve("env:9BAD_NAME")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> enabled.resolve("env:UNSET_VAR"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("is not set");
    }

    @Test
    void resolvesSecretFilesAndBlocksSymlinkEscapeOutsidePathsAndOversizedFiles() throws IOException {
        Path secretsDir = Files.createDirectories(tempDir.resolve("sec"));
        Path validFile = secretsDir.resolve("db_pass");
        Files.writeString(validFile, "s3cret-value\r\n");
        Path emptyFile = secretsDir.resolve("empty");
        Files.writeString(emptyFile, "");
        Path oversizedFile = secretsDir.resolve("huge");
        Files.write(oversizedFile, new byte[64 * 1024 + 1]);
        Path outsideFile = tempDir.resolve("outside.secret");
        Files.writeString(outsideFile, "escaped!");
        Path symlink = secretsDir.resolve("link_escape");
        Files.createSymbolicLink(symlink, outsideFile);

        SecretReferenceResolver enabled = new SecretReferenceResolver(
                new SecretReferenceResolver.Config(
                        true, List.of(), true, secretsDir,
                        "", "", "", "us-east-1", "", "", "", ""
                ),
                k -> null,
                HttpClient.newHttpClient()
        );

        assertThat(enabled.resolve("file:" + validFile.toAbsolutePath())).isEqualTo("s3cret-value");
        assertThat(enabled.resolve("file:empty")).isEmpty();
        assertThatThrownBy(() -> enabled.resolve("file:")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> enabled.resolve("file:missing_file")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> enabled.resolve("file:" + outsideFile.toAbsolutePath()))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> enabled.resolve("file:link_escape"))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("symlink escapes");
        assertThatThrownBy(() -> enabled.resolve("file:huge"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("64 KB");
    }

    @Test
    void resolvesVaultKv1SingleMountAndDefaultFieldsAndRejectsInvalidPaths() throws IOException {
        String baseUrl = startVaultMockServer(new AtomicInteger(0), new AtomicInteger(0));
        SecretReferenceResolver tokenResolver = new SecretReferenceResolver(
                new SecretReferenceResolver.Config(
                        false, List.of(), false, tempDir,
                        baseUrl, "hvs.static", "", "us-east-1", "", "", "", ""
                )
        );

        assertThatThrownBy(() -> tokenResolver.resolve("vault:")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tokenResolver.resolve("vault:///")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tokenResolver.resolve("vault:secret/../sys#password")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tokenResolver.resolve("vault:secret/bad$path#password")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tokenResolver.resolve("vault:secret/a#bad\u007Ffield")).isInstanceOf(IllegalArgumentException.class);

        assertThat(tokenResolver.resolve("vault:///secret/kv1")).isEqualTo("kv1-pass");
        assertThat(tokenResolver.resolve("vault:secret/kv1#")).isEqualTo("kv1-pass");
        assertThat(tokenResolver.resolve("vault:secret/nonobj#password")).isEqualTo("flat-pass");
        assertThat(tokenResolver.resolve("vault:singlemount#password")).isEqualTo("single-pass");
    }

    @Test
    void reportsVaultHttpErrorsMissingFieldsMalformedJsonAndConnectionFailure() throws IOException {
        String baseUrl = startVaultMockServer(new AtomicInteger(0), new AtomicInteger(0));
        SecretReferenceResolver tokenResolver = new SecretReferenceResolver(
                new SecretReferenceResolver.Config(
                        false, List.of(), false, tempDir,
                        baseUrl, "hvs.static", "", "us-east-1", "", "", "", ""
                )
        );

        assertThatThrownBy(() -> tokenResolver.resolve("vault:secret/err404#password"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("HTTP 404");
        assertThatThrownBy(() -> tokenResolver.resolve("vault:secret/err403#password"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("HTTP 403");
        assertThatThrownBy(() -> tokenResolver.resolve("vault:secret/nullfield#password"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("did not contain field");
        assertThatThrownBy(() -> tokenResolver.resolve("vault:secret/missingfield#password"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("did not contain field");
        assertThatThrownBy(() -> tokenResolver.resolve("vault:secret/badjson#password"))
                .isInstanceOf(RuntimeException.class);

        server.stop(0);
        server = null;
        assertThatThrownBy(() -> tokenResolver.resolve("vault:secret/kv1#password"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Failed to fetch secret from HashiCorp Vault");
    }

    @Test
    void handlesVaultKubernetesJwtAuthErrorsAndCachesClientToken() throws IOException {
        AtomicInteger loginMode = new AtomicInteger(0);
        AtomicInteger loginCalls = new AtomicInteger(0);
        String baseUrl = startVaultMockServer(loginMode, loginCalls);

        Path missingJwt = tempDir.resolve("no-such-jwt");
        SecretReferenceResolver missingJwtResolver = new SecretReferenceResolver(
                new SecretReferenceResolver.Config(
                        false, List.of(), false, tempDir,
                        baseUrl, "", "ns-k8s", "sdg-role", "kubernetes", missingJwt,
                        "us-east-1", "", "", "", ""
                )
        );
        assertThatThrownBy(() -> missingJwtResolver.resolve("vault:secret/kv1#password"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ServiceAccount JWT not found");

        Path jwtFile = tempDir.resolve("sa-jwt");
        Files.writeString(jwtFile, "jwt-token-body\n");
        SecretReferenceResolver k8sResolver = new SecretReferenceResolver(
                new SecretReferenceResolver.Config(
                        false, List.of(), false, tempDir,
                        baseUrl, "", "ns-k8s", "sdg-role", "kubernetes", jwtFile,
                        "us-east-1", "", "", "", ""
                )
        );

        loginMode.set(1);
        assertThatThrownBy(() -> k8sResolver.resolve("vault:secret/kv1#password"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("HTTP 500");

        loginMode.set(2);
        assertThatThrownBy(() -> k8sResolver.resolve("vault:secret/kv1#password"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("auth.client_token");

        loginMode.set(0);
        loginCalls.set(0);
        assertThat(k8sResolver.resolve("vault:secret/kv1#password")).isEqualTo("kv1-pass");
        assertThat(k8sResolver.resolve("vault:secret/kv1#password")).isEqualTo("kv1-pass");
        assertThat(loginCalls.get()).isEqualTo(1);
    }

    @Test
    void resolvesAwsSecretsManagerPlainStringAndValidatesReferenceSyntax() throws IOException {
        AtomicInteger awsMode = new AtomicInteger(0);
        String baseUrl = startAwsSecretsMockServer(awsMode);
        SecretReferenceResolver resolver = new SecretReferenceResolver(
                new SecretReferenceResolver.Config(
                        false, List.of(), false, tempDir,
                        "", "", "", "us-west-2", "AKIAKEY", "AWSSEC", "SESSIONTOK", baseUrl
                )
        );

        assertThatThrownBy(() -> resolver.resolve("aws-sm:")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> resolver.resolve("aws-sm:#password")).isInstanceOf(IllegalArgumentException.class);

        awsMode.set(0);
        assertThat(resolver.resolve("aws-sm:prod/raw-secret")).isEqualTo("raw-plain-secret");
        assertThat(resolver.resolve("aws-sm:prod/raw-secret#")).isEqualTo("raw-plain-secret");
    }

    @Test
    void reportsAwsSecretsManagerHttpErrorsMissingKeysMalformedJsonAndConnectionFailure() throws IOException {
        AtomicInteger awsMode = new AtomicInteger(1);
        String baseUrl = startAwsSecretsMockServer(awsMode);
        SecretReferenceResolver resolver = new SecretReferenceResolver(
                new SecretReferenceResolver.Config(
                        false, List.of(), false, tempDir,
                        "", "", "", "us-west-2", "AKIAKEY", "AWSSEC", "SESSIONTOK", baseUrl
                )
        );

        awsMode.set(1);
        assertThatThrownBy(() -> resolver.resolve("aws-sm:prod/db#password"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("HTTP 500");

        awsMode.set(2);
        assertThatThrownBy(() -> resolver.resolve("aws-sm:prod/db"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("SecretString");

        awsMode.set(3);
        assertThatThrownBy(() -> resolver.resolve("aws-sm:prod/db#password"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("did not contain key");

        awsMode.set(4);
        assertThatThrownBy(() -> resolver.resolve("aws-sm:prod/db#password"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("did not contain key");

        awsMode.set(5);
        assertThatThrownBy(() -> resolver.resolve("aws-sm:prod/db#password"))
                .isInstanceOf(RuntimeException.class);

        server.stop(0);
        server = null;
        assertThatThrownBy(() -> resolver.resolve("aws-sm:prod/db"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Failed to fetch secret from AWS Secrets Manager");
    }

    // ---------------------------------------------------------------------
    // SqlSafetyGuard
    // ---------------------------------------------------------------------

    @Test
    void stripsWherePrefixAndAllowsEscapedQuotesInReadOnlyWhereClause() {
        assertThat(SqlSafetyGuard.validateReadOnlyWhereClause(null)).isNull();
        assertThat(SqlSafetyGuard.validateReadOnlyWhereClause("   ")).isNull();
        assertThat(SqlSafetyGuard.validateReadOnlyWhereClause("WHERE (status = 'DELETE''s' AND region = 'US')"))
                .isEqualTo("(status = 'DELETE''s' AND region = 'US')");
    }

    @Test
    void rejectsOversizedCommentedNulAndUnbalancedWhereClauses() {
        String tooLong = "a = 1 AND " + "b = 'x' AND ".repeat(50);
        assertThatThrownBy(() -> SqlSafetyGuard.validateReadOnlyWhereClause(tooLong))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("maximum allowed length");

        assertThatThrownBy(() -> SqlSafetyGuard.validateReadOnlyWhereClause("a = 1;"))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> SqlSafetyGuard.validateReadOnlyWhereClause("a = 1 -- comment"))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> SqlSafetyGuard.validateReadOnlyWhereClause("a = 1 /* comment"))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> SqlSafetyGuard.validateReadOnlyWhereClause("a = 1 */"))
                .isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> SqlSafetyGuard.validateReadOnlyWhereClause("a = 'x\0y'"))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("NUL");

        assertThatThrownBy(() -> SqlSafetyGuard.validateReadOnlyWhereClause("status = 'A')"))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("unbalanced closing parenthesis");
        assertThatThrownBy(() -> SqlSafetyGuard.validateReadOnlyWhereClause("(status = 'A'"))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("unbalanced parentheses");
    }

    // ---------------------------------------------------------------------
    // AwsSigV4Signer
    // ---------------------------------------------------------------------

    @Test
    void awsSigV4RejectsBlankCredentialsAndUriEncodesSpecialCharacters() {
        AwsSigV4Signer.Credentials emptyCreds = new AwsSigV4Signer.Credentials(null, null, "   ");
        assertThat(emptyCreds.accessKey()).isEmpty();
        assertThat(emptyCreds.secretKey()).isEmpty();
        assertThat(emptyCreds.sessionToken()).isNull();

        assertThatThrownBy(() -> AwsSigV4Signer.signHeaders(
                "GET", URI.create("https://s3.amazonaws.com/bucket"), "us-east-1", "s3", emptyCreds, null, null))
                .isInstanceOf(IllegalStateException.class);

        AwsSigV4Signer.Credentials missingSecret = new AwsSigV4Signer.Credentials("AKIA", "  ", null);
        assertThatThrownBy(() -> AwsSigV4Signer.signHeaders(
                "GET", URI.create("https://s3.amazonaws.com/bucket"), "us-east-1", "s3", missingSecret, null, null))
                .isInstanceOf(IllegalStateException.class);

        assertThat(AwsSigV4Signer.uriEncode(null)).isEmpty();
        assertThat(AwsSigV4Signer.uriEncode("a b*c~d")).isEqualTo("a%20b%2Ac~d");
    }

    @Test
    void awsSigV4SignsDefaultPortsSortedQueriesExtraHeadersAndCustomPorts() {
        AwsSigV4Signer.Credentials creds = new AwsSigV4Signer.Credentials("AKIA123", "SECRET456", "TOK789");
        Clock fixed = Clock.fixed(Instant.parse("2026-06-15T12:00:00Z"), ZoneOffset.UTC);

        Map<String, String> hDefault = AwsSigV4Signer.signHeaders(
                "GET", URI.create("http://s3.example.com:80"), "  ", "", creds, null, null, fixed);
        assertThat(hDefault.get("Authorization"))
                .contains("/20260615/us-east-1/s3/aws4_request");
        assertThat(hDefault).containsKey("x-amz-security-token");

        Map<String, String> extra = new HashMap<>();
        extra.put("Host", "override.ignored");
        extra.put("X-Custom", "  a   b  ");
        extra.put(null, "ignored");
        extra.put("X-Null-Val", null);

        Map<String, String> hQuery = AwsSigV4Signer.signHeaders(
                "PUT",
                URI.create("https://s3.example.com:443/my%20bucket/file+1?b=2&&uploads&b=1&a=hello%20world"),
                null,
                null,
                creds,
                "payload".getBytes(StandardCharsets.UTF_8),
                extra,
                fixed
        );
        assertThat(hQuery).containsEntry("X-Custom", "a   b");
        assertThat(hQuery).doesNotContainKey("Host");
        assertThat(hQuery.get("Authorization"))
                .contains("SignedHeaders=host;x-amz-content-sha256;x-amz-date;x-amz-security-token;x-custom");

        Map<String, String> hCustomPort = AwsSigV4Signer.signHeaders(
                "POST",
                URI.create("http://minio.local:9000/bucket/key"),
                "eu-central-1",
                "s3",
                new AwsSigV4Signer.Credentials("AKIA", "SEC", null),
                new byte[0],
                Map.of("Content-Type", "application/json")
        );
        assertThat(hCustomPort).doesNotContainKey("x-amz-security-token");
        assertThat(hCustomPort.get("Authorization")).contains("eu-central-1/s3/aws4_request");
    }
}
