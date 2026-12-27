package dev.sdg.server.api;

import dev.sdg.core.security.JdbcSecurityValidator;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.WorkspaceService;
import dev.sdg.server.jobs.RunQuotaService;
import dev.sdg.server.storage.ArtifactRetentionService;
import dev.sdg.server.storage.AuditStore;
import dev.sdg.server.storage.RunRecord;
import dev.sdg.server.storage.RunStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Generates scrubbed diagnostic ZIP support bundles for {@code GET /api/admin/support-bundle},
 * stripping passwords, private keys, API/Vault/AWS tokens, URL userinfo, and dynamic secret refs.
 */
@Service
public class SupportBundleService {

    private static final Logger log = LoggerFactory.getLogger(SupportBundleService.class);

    private static final Pattern PEM_PRIVATE_KEY = Pattern.compile(
            "(?s)-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----.*?-----END [A-Z0-9 ]*PRIVATE KEY-----");
    private static final Pattern URL_USERINFO = Pattern.compile(
            "([a-zA-Z][a-zA-Z0-9+.-]*://[^/@\\s'\"]*:)[^@\\s'\"]+(@)");
    private static final Pattern AUTH_HEADER = Pattern.compile(
            "(?i)(Authorization\\s*:\\s*(?:Bearer|Basic)\\s+)[^\\s,;'\"]+");
    private static final Pattern SDG_API_KEY_HEADER = Pattern.compile(
            "(?i)(X-SDG-API-Key\\s*:\\s*)[^\\s,;'\"]+");
    private static final Pattern VAULT_TOKEN_HEADER = Pattern.compile(
            "(?i)(X-Vault-Token\\s*:\\s*)[^\\s,;'\"]+");
    private static final Pattern SDG_PAT_TOKEN = Pattern.compile("\\bsdg_pat_[A-Za-z0-9._-]+");
    private static final Pattern AWS_KEY_ID = Pattern.compile("(?<![A-Z0-9])(AKIA|ASIA)[0-9A-Z]{16}(?![A-Z0-9])");
    private static final Pattern DYNAMIC_SECRET_REF = Pattern.compile(
            "(?i)\\b(rds-iam:|vault-db:|vault:|aws-sm:)[^\\s,;'\")\\]}]+");
    private static final Pattern SENSITIVE_KV = Pattern.compile(
            "(?i)(\"?[A-Za-z0-9_.-]{0,64}(?:password|passwd|pwd|secret|token|private[_-]?key|api[_-]?key|signing[_-]?key|"
                    + "encryption[_-]?key|key[_-]?material|access[_-]?key|master[_-]?key|auth[_-]?key|credential|"
                    + "aws_?secret_?access_?key|aws_?session_?token|x-amz-signature|x-amz-security-token|"
                    + "x-amz-credential|deferredRequestJson)[A-Za-z0-9_.-]{0,64}\"?\\s*[:=]\\s*)"
                    + "(\"[^\"\\r\\n]*\"|'[^'\\r\\n]*'|[^\\s,;}\\]\\r\\n]+)");
    private static final Pattern YAML_BLOCK_HEADER = Pattern.compile(
            "^([ \\t]*)([^:#\\r\\n]+?)[ \\t]*:[ \\t]*([|>][+-]?)[ \\t]*(?:#.*)?$");

    private final SdgProperties props;
    private final WorkspaceService workspaceService;
    private final RunStore runStore;
    private final AuditStore auditStore;
    private final ArtifactRetentionService retentionService;
    private final RunQuotaService quotaService;
    private final JsonMapper mapper = JsonMapper.builder().build();

    public SupportBundleService(
            SdgProperties props,
            WorkspaceService workspaceService,
            RunStore runStore,
            AuditStore auditStore,
            ArtifactRetentionService retentionService,
            RunQuotaService quotaService
    ) {
        this.props = props;
        this.workspaceService = workspaceService;
        this.runStore = runStore;
        this.auditStore = auditStore;
        this.retentionService = retentionService;
        this.quotaService = quotaService;
    }

    public void writeSupportBundle(OutputStream out, OpsDtos.KmsStatus kmsStatus) throws IOException {
        try (ZipOutputStream zos = new ZipOutputStream(out)) {
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("generatedAt", Instant.now().toString());
            summary.put("appName", props.appName());
            summary.put("storageMode", workspaceService.storageMode());
            summary.put("storageEngine", workspaceService.storageEngineLabel());
            summary.put("authMode", props.auth().mode());
            summary.put("kmsStatus", kmsStatus);
            summary.put("retentionStatus", retentionService.getStatus());
            summary.put("quotaStatus", quotaService.getClusterStatus());
            summary.put("auditVerification", auditStore.verifyChain());
            writeScrubbedEntry(zos, "bundle-summary.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsString(summary));

            Map<String, Object> safeConfig = new LinkedHashMap<>();
            safeConfig.put("metaDbUrl", props.metaDb().url());
            safeConfig.put("metaDbMigrationMode", props.metaDb().migrationMode());
            safeConfig.put("artifactsBackend", props.artifacts().backend());
            safeConfig.put("s3Endpoint", props.artifacts().s3().endpoint());
            safeConfig.put("s3Bucket", props.artifacts().s3().bucket());
            safeConfig.put("redisUrl", props.redisUrl());
            safeConfig.put("auditFailClosed", props.audit().isFailClosed());
            safeConfig.put("auditCheckpointInterval", props.audit().effectiveCheckpointInterval());
            safeConfig.put("approval", props.approval());
            writeScrubbedEntry(zos, "server-config.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsString(safeConfig));

            var runs = runStore.findPage(null, 0, 100).stream().map(RunRecord::toResponse).toList();
            writeScrubbedEntry(zos, "recent-runs.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsString(runs));

            var auditEntries = auditStore.listChainEntries(null, 250);
            writeScrubbedEntry(zos, "audit-chain.json", mapper.writerWithDefaultPrettyPrinter().writeValueAsString(auditEntries));

            List<String> workspaces = workspaceService.listWorkspaces().stream()
                    .map(w -> w.name())
                    .toList();
            for (String ws : workspaces) {
                try {
                    String yaml = workspaceService.getConfigYaml(ws);
                    writeScrubbedEntry(zos, "projects/" + ws + "/sdg-project.yaml", yaml);
                } catch (Exception ex) {
                    log.debug("Skipping unreadable project config {} in support bundle: {}", ws, ex.getMessage());
                }
            }
        }
    }

    public static String scrub(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        String out = scrubYamlBlockScalars(input);
        out = PEM_PRIVATE_KEY.matcher(out).replaceAll(
                "-----BEGIN PRIVATE KEY-----\n***REDACTED***\n-----END PRIVATE KEY-----");
        out = JdbcSecurityValidator.sanitizeErrorMessage(out);
        out = URL_USERINFO.matcher(out).replaceAll("$1***$2");
        out = AUTH_HEADER.matcher(out).replaceAll("$1***");
        out = SDG_API_KEY_HEADER.matcher(out).replaceAll("$1***");
        out = VAULT_TOKEN_HEADER.matcher(out).replaceAll("$1***");
        out = SDG_PAT_TOKEN.matcher(out).replaceAll("sdg_pat_***");
        out = AWS_KEY_ID.matcher(out).replaceAll("$1****************");
        out = DYNAMIC_SECRET_REF.matcher(out).replaceAll("$1***");
        return scrubSensitiveKeyValues(out);
    }

    private void writeScrubbedEntry(ZipOutputStream zos, String name, String content) throws IOException {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(scrub(content).getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
    }

    private static String scrubSensitiveKeyValues(String input) {
        Matcher m = SENSITIVE_KV.matcher(input);
        StringBuilder sb = new StringBuilder(input.length());
        while (m.find()) {
            String prefix = m.group(1);
            String val = m.group(2);
            String replacement;
            if (val.startsWith("\"") && val.endsWith("\"") && val.length() >= 2) {
                replacement = "\"***\"";
            } else if (val.startsWith("'") && val.endsWith("'") && val.length() >= 2) {
                replacement = "'***'";
            } else {
                replacement = "***";
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(prefix + replacement));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String scrubYamlBlockScalars(String input) {
        String[] lines = input.split("\r?\n", -1);
        StringBuilder out = new StringBuilder(input.length());
        int skippingBaseIndent = -1;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (skippingBaseIndent >= 0) {
                if (line.trim().isEmpty()) continue;
                if (leadingSpaces(line) > skippingBaseIndent) continue;
                skippingBaseIndent = -1;
            }
            Matcher m = YAML_BLOCK_HEADER.matcher(line);
            if (m.matches() && isSensitiveKey(m.group(2))) {
                String indentStr = m.group(1);
                skippingBaseIndent = leadingSpaces(indentStr);
                if (i > 0) out.append('\n');
                out.append(indentStr).append(m.group(2)).append(": ***REDACTED***");
                continue;
            }
            if (i > 0) out.append('\n');
            out.append(line);
        }
        return out.toString();
    }

    private static int leadingSpaces(String s) {
        int n = 0;
        while (n < s.length() && (s.charAt(n) == ' ' || s.charAt(n) == '\t')) n++;
        return n;
    }

    private static boolean isSensitiveKey(String rawKey) {
        String k = rawKey.trim().replace("\"", "").replace("'", "").toLowerCase(Locale.ROOT);
        return k.contains("password") || k.contains("passwd") || k.equals("pwd")
                || k.contains("secret") || k.contains("token")
                || k.contains("privatekey") || k.contains("private_key") || k.contains("private-key")
                || k.contains("apikey") || k.contains("api_key") || k.contains("api-key")
                || k.contains("signingkey") || k.contains("signing_key") || k.contains("signing-key")
                || k.contains("encryptionkey") || k.contains("encryption_key") || k.contains("encryption-key")
                || k.contains("accesskey") || k.contains("access_key") || k.contains("access-key")
                || k.contains("masterkey") || k.contains("master_key") || k.contains("master-key")
                || k.contains("authkey") || k.contains("auth_key") || k.contains("auth-key")
                || k.contains("credential") || k.contains("pem")
                || k.contains("keymaterial") || k.contains("key_material") || k.contains("key-material");
    }
}
