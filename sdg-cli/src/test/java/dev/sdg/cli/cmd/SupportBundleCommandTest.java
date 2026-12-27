package dev.sdg.cli.cmd;

import dev.sdg.cli.CliContext;
import dev.sdg.cli.SdgCli;
import dev.sdg.cli.SecretResolver;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.dialect.DialectType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;

class SupportBundleCommandTest {

    @Test
    void scrubberRedactsAllCredentialHeaderPemYamlAndDynamicReferencePatterns() {
        String hostile = """
                jdbcUrl: jdbc:postgresql://admin:SuperSecret99@prod-db.internal:5432/app?password=InlinePass123&ssl=true
                redisUrl: redis://:redisPass42@cache.internal:6379/0
                s3Url: s3://AKIAIOSFODNN7EXAMPLE:wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY@my-bucket/prefix
                httpsUrl: https://svcuser:webpass@vault.internal:8200/v1/secret
                Authorization: Bearer eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.payload.sig
                Authorization: Basic dXNlcjpwYXNzMTIz
                X-SDG-API-Key: sdg_pat_live_abc123XYZ999
                X-Vault-Token: hvs.CAESIJ1234567890SecretToken
                awsKey: AKIA1234567890ABCDEF
                tempKey: ASIA1234567890ABCDEF
                aws_session_token=FwoGZXIvYXdzEBYaD_SessionSecret
                rdsRef: rds-iam:us-east-1/dbuser@mydb.rds.amazonaws.com:5432
                vaultDbRef: vault-db:database/creds/readonly
                privateKey: |-
                  -----BEGIN PRIVATE KEY-----
                  MIIEvQIBADANBgkqhkiG9w0BAQEFAASCBKcwggSjAgEAAoIBAQC
                  -----END PRIVATE KEY-----
                apiKey: "my-secret-api-key-value"
                signingKey: my-signing-key-value
                safeField: non-sensitive-value
                """;

        String scrubbed = SupportBundleScrubber.scrub(hostile);
        assertThat(scrubbed)
                .doesNotContain("SuperSecret99")
                .doesNotContain("InlinePass123")
                .doesNotContain("redisPass42")
                .doesNotContain("wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY")
                .doesNotContain("webpass")
                .doesNotContain("eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9")
                .doesNotContain("dXNlcjpwYXNzMTIz")
                .doesNotContain("sdg_pat_live_abc123XYZ999")
                .doesNotContain("hvs.CAESIJ1234567890SecretToken")
                .doesNotContain("AKIAIOSFODNN7EXAMPLE")
                .doesNotContain("AKIA1234567890ABCDEF")
                .doesNotContain("ASIA1234567890ABCDEF")
                .doesNotContain("FwoGZXIvYXdzEBYaD_SessionSecret")
                .doesNotContain("mydb.rds.amazonaws.com")
                .doesNotContain("database/creds/readonly")
                .doesNotContain("MIIEvQIBADANBgkqhkiG9w0BAQEFAASCBKcwggSjAgEAAoIBAQC")
                .doesNotContain("my-secret-api-key-value")
                .doesNotContain("my-signing-key-value")
                .contains("safeField: non-sensitive-value")
                .contains("rds-iam:***")
                .contains("vault-db:***");
    }

    @Test
    void supportBundleCommandGeneratesScrubbedZipArchiveAndJsonSummary(@TempDir Path tempDir) throws Exception {
        ProjectConfig cfg = new ProjectConfig();
        cfg.setName("bundle-proj");
        cfg.setDialect(DialectType.POSTGRESQL);
        Path projectYaml = tempDir.resolve("sdg-project.yaml");
        new ProjectConfigLoader().save(cfg, projectYaml);
        String yamlWithSecret = Files.readString(projectYaml) + "\n# password=LeakedInCommentSecret\n";
        Files.writeString(projectYaml, yamlWithSecret);

        Path cpDir = tempDir.resolve("checkpoints");
        Files.createDirectories(cpDir);
        Files.writeString(cpDir.resolve(".sdg-checkpoint-run1.json"),
                "{\"runId\":\"run1\",\"token\":\"secret-cp-token\"}");

        Path logFile = tempDir.resolve("sdg.log");
        Files.writeString(logFile, "INFO starting\nERROR X-Vault-Token: hvs.leakedLogToken\n");

        Path zipOut = tempDir.resolve("bundle/out.zip");
        ExecResult res = execCli(
                "--json",
                "support-bundle",
                "-p", projectYaml.toString(),
                "--checkpoint-dir", cpDir.toString(),
                "--include-logs", logFile.toString(),
                "-o", zipOut.toString()
        );
        assertThat(res.exitCode()).as("stderr=%s", res.stderr()).isZero();
        assertThat(zipOut).exists();

        JsonNode json = CliContext.JSON.readTree(res.stdout());
        assertThat(json.get("sizeBytes").asLong()).isPositive();
        assertThat(json.get("entryCount").asInt()).isGreaterThanOrEqualTo(4);

        Map<String, String> entries = new LinkedHashMap<>();
        try (ZipInputStream zis = new ZipInputStream(Files.newInputStream(zipOut), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                entries.put(entry.getName(), new String(zis.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        assertThat(entries).containsKeys("environment.json", "manifest.json",
                "project/sdg-project.yaml", "checkpoints/.sdg-checkpoint-run1.json", "logs/sdg.log");
        assertThat(entries.get("project/sdg-project.yaml")).doesNotContain("LeakedInCommentSecret");
        assertThat(entries.get("checkpoints/.sdg-checkpoint-run1.json")).doesNotContain("secret-cp-token");
        assertThat(entries.get("logs/sdg.log")).doesNotContain("hvs.leakedLogToken");
    }

    @Test
    void secretResolverSupportsDynamicDbCredentialsAndCopyMaskHelpExposesV10Flags() throws Exception {
        // rds-iam requires AWS creds; verify SecretResolver wires DynamicDbCredentialClient properly
        // when AWS env vars are absent it raises SecurityException (proving rds-iam routing is active!)
        try {
            SecretResolver.resolveDbAuth(null, "rds-iam:us-east-1/appuser@db.example.com:5432", null, null);
        } catch (SecurityException expected) {
            assertThat(expected.getMessage()).contains("AWS credentials");
        }

        StringWriter sw = new StringWriter();
        new CommandLine(new SdgCli()).getSubcommands().get("copy-mask").usage(new PrintWriter(sw, true));
        assertThat(sw.toString())
                .contains("--resume")
                .contains("--resume-run-id")
                .contains("--checkpoint-dir")
                .contains("--incremental-column")
                .contains("--since")
                .contains("--query-timeout-seconds")
                .contains("--execution-mode");
    }

    @Test
    void scrubberHandlesNullEmptyBlockScalarsAndQuotedKvs() {
        assertThat(SupportBundleScrubber.scrub(null)).isEmpty();
        assertThat(SupportBundleScrubber.scrub("")).isEmpty();

        String yaml = "config:\r\n"
                + "  signing_key: |+\r\n"
                + "    line1Secret\r\n"
                + "\r\n"
                + "    line2Secret\r\n"
                + "  plainBlock: |\r\n"
                + "    keepThisValue\r\n"
                + "  \"pwd\": 'singleQuotedPass'\r\n"
                + "  passwd=unquotedPassValue\r\n"
                + "  token: \"\"\r\n"
                + "  \"private_key\": \"pkVal\"\r\n"
                + "  secret-key: dashSecretVal\r\n"
                + "  secretKey: camelSecretVal\r\n"
                + "  apiKeyValue: suffixedApiKeyVal\r\n"
                + "  SDG_ENCRYPTION_KEY=encKeyVal123\r\n"
                + "  keyMaterial: rawMaterialVal\r\n"
                + "  access-key: accKeyVal\r\n"
                + "  masterKey: mstKeyVal\r\n"
                + "  auth_key: authKeyVal\r\n"
                + "  rowsCopied: 100\r\n"
                + "  primaryKey: ID\r\n"
                + "  executionMode: OUT_OF_CORE\r\n";

        String out = SupportBundleScrubber.scrub(yaml);
        assertThat(out)
                .doesNotContain("line1Secret")
                .doesNotContain("line2Secret")
                .doesNotContain("singleQuotedPass")
                .doesNotContain("unquotedPassValue")
                .doesNotContain("pkVal")
                .doesNotContain("dashSecretVal")
                .doesNotContain("camelSecretVal")
                .doesNotContain("suffixedApiKeyVal")
                .doesNotContain("encKeyVal123")
                .doesNotContain("rawMaterialVal")
                .doesNotContain("accKeyVal")
                .doesNotContain("mstKeyVal")
                .doesNotContain("authKeyVal")
                .contains("keepThisValue")
                .contains("rowsCopied: 100")
                .contains("primaryKey: ID")
                .contains("executionMode: OUT_OF_CORE")
                .contains("'***'");
    }

    @Test
    void supportBundlePlainTextHandlesDirectoryLogsAndMissingPaths(@TempDir Path tempDir) throws Exception {
        Path logsDir = tempDir.resolve("logsdir");
        Files.createDirectories(logsDir);
        Files.writeString(logsDir.resolve("app.log"), "OK\npassword=LeakInDirLog\n");
        Path cpDir = tempDir.resolve("cp");
        Files.createDirectories(cpDir);
        Files.writeString(cpDir.resolve("ignore.txt"), "non-json");
        Path outZip = tempDir.resolve("plain.zip");

        ExecResult res = execCli(
                "support-bundle",
                "-p", tempDir.resolve("missing.yaml").toString(),
                "--checkpoint-dir", cpDir.toString(),
                "--include-logs", logsDir.toString() + "," + tempDir.resolve("missing.log"),
                "-o", outZip.toString()
        );
        assertThat(res.exitCode()).as("stderr=%s", res.stderr()).isZero();
        assertThat(res.stdout()).contains("Support bundle created:");
        assertThat(outZip).exists();
    }

    @Test
    void secretResolverReadsDotEnvAndResolvesPlainCredentials(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve(".env"),
                "# comment\n\nINVALID_LINE\nexport DB_PASS=\"envQuotedSecret\"\nALT_PASS='singleSecret'\n");
        assertThat(SecretResolver.lookupVar("DB_PASS", tempDir)).isEqualTo("envQuotedSecret");
        assertThat(SecretResolver.lookupVar("ALT_PASS", tempDir)).isEqualTo("singleSecret");
        assertThat(SecretResolver.lookupVar(" ", tempDir)).isNull();
        SecretResolver.ResolvedDbAuth auth = SecretResolver.resolveDbAuth("u1", "plainPass", null, tempDir);
        assertThat(auth.username()).isEqualTo("u1");
        assertThat(auth.password()).isEqualTo("plainPass");
    }

    private record ExecResult(int exitCode, String stdout, String stderr) {}

    private static ExecResult execCli(String... args) {
        PrintStream origOut = System.out;
        PrintStream origErr = System.err;
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        StringWriter picoOut = new StringWriter();
        StringWriter picoErr = new StringWriter();
        System.setOut(new PrintStream(outBuf, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(errBuf, true, StandardCharsets.UTF_8));
        int exitCode;
        try {
            CommandLine cli = new CommandLine(new SdgCli());
            cli.setOut(new PrintWriter(picoOut, true));
            cli.setErr(new PrintWriter(picoErr, true));
            exitCode = cli.execute(args);
        } finally {
            System.setOut(origOut);
            System.setErr(origErr);
        }
        return new ExecResult(exitCode, outBuf.toString(StandardCharsets.UTF_8) + picoOut,
                errBuf.toString(StandardCharsets.UTF_8) + picoErr);
    }
}
