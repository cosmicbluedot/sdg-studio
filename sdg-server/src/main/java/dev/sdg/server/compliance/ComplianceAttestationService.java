package dev.sdg.server.compliance;

import dev.sdg.core.config.FpeColumnConfig;
import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.profiler.StatisticalProfile;
import dev.sdg.server.ApiDtos;
import dev.sdg.server.GenerationJobService;
import dev.sdg.server.WorkspaceService;
import dev.sdg.server.storage.ContentHashing;
import dev.sdg.server.webhooks.WebhookService;
import org.springframework.stereotype.Service;
import org.springframework.web.util.HtmlUtils;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.*;

/**
 * Generates auditor-ready, integrity-hashed PII compliance attestation certificates for completed
 * generation / Copy &amp; Mask runs and zero-PII statistical profiles.
 *
 * <p>Never includes raw data rows, database passwords, or masking/FPE secrets. When
 * {@code SDG_MASK_SECRET} is configured, also attaches an HMAC-SHA256 signature alongside the
 * canonical SHA-256 body digest.</p>
 */
@Service
public class ComplianceAttestationService {

    private final GenerationJobService jobService;
    private final WorkspaceService workspaceService;
    private final JsonMapper mapper = JsonMapper.builder().build();

    public ComplianceAttestationService(GenerationJobService jobService, WorkspaceService workspaceService) {
        this.jobService = jobService;
        this.workspaceService = workspaceService;
    }

    public Map<String, Object> buildRunAttestation(String runId) {
        ApiDtos.RunStatusResponse run = jobService.getRun(runId); // enforces RUN_READ
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("attestationId", "att_run_" + run.runId());
        body.put("schemaVersion", 1);
        body.put("kind", "RUN_EXECUTION");
        body.put("generatedAt", Instant.now().toString());
        body.put("project", run.workspace());
        body.put("runId", run.runId());
        body.put("status", run.status());
        body.put("triggeredBy", run.triggeredBy() != null ? run.triggeredBy() : "unknown");
        body.put("startedAt", run.startedAt() != null ? run.startedAt().toString() : null);
        body.put("finishedAt", run.finishedAt() != null ? run.finishedAt().toString() : null);
        body.put("formats", run.formats() != null ? run.formats().stream().map(Enum::name).toList() : List.of());
        body.put("rowsEmitted", run.rowsEmitted());

        if (run.qualityReport() != null) {
            body.put("seed", run.qualityReport().seed());
            body.put("durationMs", run.qualityReport().durationMs());
            body.put("allAssertionsPassed", run.qualityReport().allAssertionsPassed());
            body.put("assertionCount", run.qualityReport().assertions() != null ? run.qualityReport().assertions().size() : 0);
        }

        if (run.copyMaskAudit() != null) {
            ApiDtos.CopyMaskAudit audit = run.copyMaskAudit();
            body.put("totalRowsCopied", audit.totalRowsCopied());
            body.put("totalValuesMasked", audit.totalValuesMasked());
            body.put("piiLeakChecksFailed", audit.piiLeakChecksFailed());
            body.put("fkMode", audit.fkMode() != null ? audit.fkMode().name() : null);
            body.put("maskedColumns", audit.maskedColumns() != null ? audit.maskedColumns() : List.of());
            body.put("rowsByTable", audit.rowsByTable() != null ? audit.rowsByTable() : Map.of());
        } else {
            body.put("piiLeakChecksFailed", 0L);
            body.put("maskedColumns", List.of());
        }

        try {
            ProjectConfig cfg = workspaceService.getConfig(run.workspace());
            body.put("configuredMaskingPolicies", summarizeMaskingPolicies(cfg != null ? cfg.getMasking() : null));
        } catch (Exception ignored) {
            body.put("configuredMaskingPolicies", List.of());
        }

        return seal(body);
    }

    public Map<String, Object> buildProfileAttestation(String project, StatisticalProfile profile) throws Exception {
        String safe = WorkspaceService.sanitizeWorkspaceName(project);
        workspaceService.getConfig(safe); // enforces PROJECT_READ
        StatisticalProfile.PrivacySettings p = profile != null && profile.privacy() != null
                ? profile.privacy()
                : StatisticalProfile.PrivacySettings.defaults();

        Map<String, Object> privacy = new LinkedHashMap<>();
        privacy.put("differentialPrivacyEnabled", p.differentialPrivacyEnabled());
        privacy.put("epsilon", p.epsilon());
        privacy.put("kAnonymityThreshold", p.kAnonymityThreshold());
        privacy.put("maxSampleRowsPerTable", p.maxSampleRowsPerTable());
        privacy.put("suppressPiiHistograms", p.suppressPiiHistograms());
        privacy.put("seed", p.seed());

        List<Map<String, Object>> findings = new ArrayList<>();
        if (profile != null && profile.piiFindings() != null) {
            for (StatisticalProfile.PiiFinding f : profile.piiFindings()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("table", f.table());
                row.put("column", f.column());
                row.put("category", f.category());
                row.put("confidence", f.confidence());
                row.put("suggestedMaskStrategy", f.strategy() != null ? f.strategy().name() : null);
                findings.add(row);
            }
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("attestationId", "att_prof_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        body.put("schemaVersion", 1);
        body.put("kind", "ZERO_PII_PROFILE");
        body.put("generatedAt", Instant.now().toString());
        body.put("project", safe);
        body.put("sourceKind", profile != null ? profile.sourceKind() : "UNKNOWN");
        body.put("dialect", profile != null ? profile.dialect() : "UNKNOWN");
        body.put("tablesProfiled", profile != null ? profile.tables().size() : 0);
        body.put("rawRowsRetained", 0);
        body.put("privacy", privacy);
        body.put("piiFindings", findings);
        return seal(body);
    }

    private Map<String, Object> seal(Map<String, Object> body) {
        String canonicalJson = mapper.writeValueAsString(body);
        String sha256 = ContentHashing.sha256Hex(canonicalJson);
        Map<String, Object> sealed = new LinkedHashMap<>(body);
        Map<String, Object> integrity = new LinkedHashMap<>();
        integrity.put("canonicalSha256", sha256);
        String hmacKey = System.getenv("SDG_MASK_SECRET");
        if (hmacKey != null && !hmacKey.isBlank()) {
            integrity.put("signatureMode", "HMAC-SHA256");
            integrity.put("hmacSha256", WebhookService.computeHmacSha256(hmacKey, sha256));
        } else {
            integrity.put("signatureMode", "SHA-256");
        }
        sealed.put("integrity", integrity);
        return sealed;
    }

    private static List<Map<String, Object>> summarizeMaskingPolicies(MaskingConfig masking) {
        if (masking == null || masking.getTables() == null || masking.getTables().isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        Map<String, Map<String, FpeColumnConfig>> fpe = masking.getFpeOptions() != null ? masking.getFpeOptions() : Map.of();
        for (Map.Entry<String, Map<String, DataMasker.MaskStrategy>> te : masking.getTables().entrySet()) {
            if (te.getValue() == null) continue;
            Map<String, FpeColumnConfig> tableFpe = fpe.getOrDefault(te.getKey(), Map.of());
            for (Map.Entry<String, DataMasker.MaskStrategy> ce : te.getValue().entrySet()) {
                if (ce.getValue() == null) continue;
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("table", te.getKey());
                row.put("column", ce.getKey());
                row.put("strategy", ce.getValue().name());
                FpeColumnConfig fc = tableFpe.get(ce.getKey());
                if (fc != null) {
                    if (fc.getTweak() != null) row.put("fpeTweak", fc.getTweak());
                    if (fc.getPreservePrefix() != null) row.put("preservePrefix", fc.getPreservePrefix());
                    if (fc.getPreserveSuffix() != null) row.put("preserveSuffix", fc.getPreserveSuffix());
                }
                out.add(row);
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    public String toMarkdown(Map<String, Object> cert) {
        StringBuilder sb = new StringBuilder();
        sb.append("# SDG Studio PII Compliance Attestation\n\n");
        sb.append("- **Attestation ID:** `").append(cert.get("attestationId")).append("`\n");
        sb.append("- **Kind:** `").append(cert.get("kind")).append("`\n");
        sb.append("- **Project:** `").append(cert.get("project")).append("`\n");
        sb.append("- **Generated At:** ").append(cert.get("generatedAt")).append("\n");
        if (cert.get("runId") != null) {
            sb.append("- **Run ID:** `").append(cert.get("runId")).append("`\n");
            sb.append("- **Status:** `").append(cert.get("status")).append("`\n");
            sb.append("- **Triggered By:** ").append(cert.get("triggeredBy")).append("\n");
            sb.append("- **Rows Emitted:** ").append(cert.get("rowsEmitted")).append("\n");
            if (cert.get("seed") != null) sb.append("- **Deterministic Seed:** `").append(cert.get("seed")).append("`\n");
            if (cert.get("allAssertionsPassed") != null) {
                sb.append("- **All Quality Assertions Passed:** `").append(cert.get("allAssertionsPassed")).append("`\n");
            }
            sb.append("- **PII Leak Checks Failed:** `").append(cert.getOrDefault("piiLeakChecksFailed", 0)).append("`\n");
            if (cert.get("totalValuesMasked") != null) {
                sb.append("- **Total Values Masked:** ").append(cert.get("totalValuesMasked")).append("\n");
            }
        }
        if (cert.get("privacy") instanceof Map<?, ?> priv) {
            sb.append("\n## Privacy Safeguards\n\n");
            sb.append("- **Differential Privacy Enabled:** `").append(priv.get("differentialPrivacyEnabled")).append("`\n");
            if (priv.get("epsilon") != null) sb.append("- **Epsilon (ε):** `").append(priv.get("epsilon")).append("`\n");
            sb.append("- **k-Anonymity Threshold:** `").append(priv.get("kAnonymityThreshold")).append("`\n");
            sb.append("- **PII Histograms Suppressed:** `").append(priv.get("suppressPiiHistograms")).append("`\n");
            sb.append("- **Raw Rows Retained:** `0`\n");
        }
        if (cert.get("configuredMaskingPolicies") instanceof List<?> policies && !policies.isEmpty()) {
            sb.append("\n## Configured Masking / FPE Policies (Zero Secrets)\n\n");
            sb.append("| Table | Column | Strategy | FPE Tweak |\n|---|---|---|---|\n");
            for (Object item : policies) {
                Map<String, Object> m = (Map<String, Object>) item;
                sb.append("| `").append(m.get("table")).append("` | `").append(m.get("column"))
                        .append("` | `").append(m.get("strategy")).append("` | ")
                        .append(m.get("fpeTweak") != null ? "`" + m.get("fpeTweak") + "`" : "—").append(" |\n");
            }
        }
        if (cert.get("integrity") instanceof Map<?, ?> integrity) {
            sb.append("\n## Integrity Verification\n\n");
            sb.append("- **Signature Mode:** `").append(integrity.get("signatureMode")).append("`\n");
            sb.append("- **Canonical SHA-256:** `").append(integrity.get("canonicalSha256")).append("`\n");
            if (integrity.get("hmacSha256") != null) {
                sb.append("- **HMAC-SHA256:** `").append(integrity.get("hmacSha256")).append("`\n");
            }
        }
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    public String toHtml(Map<String, Object> cert) {
        Map<String, Object> integrity = (Map<String, Object>) cert.getOrDefault("integrity", Map.of());
        StringBuilder rows = new StringBuilder();
        addKv(rows, "Attestation ID", cert.get("attestationId"));
        addKv(rows, "Kind", cert.get("kind"));
        addKv(rows, "Project", cert.get("project"));
        addKv(rows, "Generated At", cert.get("generatedAt"));
        if (cert.get("runId") != null) {
            addKv(rows, "Run ID", cert.get("runId"));
            addKv(rows, "Status", cert.get("status"));
            addKv(rows, "Triggered By", cert.get("triggeredBy"));
            addKv(rows, "Rows Emitted", cert.get("rowsEmitted"));
            if (cert.get("seed") != null) addKv(rows, "Seed", cert.get("seed"));
            if (cert.get("allAssertionsPassed") != null) addKv(rows, "Assertions Passed", cert.get("allAssertionsPassed"));
            addKv(rows, "PII Leak Checks Failed", cert.getOrDefault("piiLeakChecksFailed", 0));
            if (cert.get("totalValuesMasked") != null) addKv(rows, "Values Masked", cert.get("totalValuesMasked"));
        }
        if (cert.get("privacy") instanceof Map<?, ?> priv) {
            addKv(rows, "Differential Privacy", priv.get("differentialPrivacyEnabled"));
            if (priv.get("epsilon") != null) addKv(rows, "Epsilon (ε)", priv.get("epsilon"));
            addKv(rows, "k-Anonymity Threshold", priv.get("kAnonymityThreshold"));
            addKv(rows, "Raw Rows Retained", 0);
        }
        return """
                <!doctype html>
                <html lang="en">
                <head>
                  <meta charset="utf-8" />
                  <meta name="viewport" content="width=device-width, initial-scale=1" />
                  <title>SDG Studio Compliance Attestation</title>
                  <style>
                    body { font: 14px/1.55 system-ui, -apple-system, sans-serif; color:#09090b; background:#fafafa; margin:0; padding:32px; }
                    .card { max-width:820px; margin:0 auto; background:#fff; border:1px solid #e4e4e7; border-radius:10px; padding:28px 32px; }
                    h1 { margin:0 0 4px; font-size:20px; letter-spacing:-0.02em; }
                    .sub { color:#52525b; font-size:13px; margin-bottom:20px; }
                    table { width:100%; border-collapse:collapse; margin-top:12px; }
                    th, td { text-align:left; padding:8px 10px; border-bottom:1px solid #e4e4e7; font-size:13px; }
                    th { color:#52525b; width:240px; font-weight:600; }
                    code { font: 12px ui-monospace, SFMono-Regular, monospace; word-break:break-all; }
                    .seal { margin-top:20px; padding:12px 14px; background:#f4f4f5; border:1px solid #d4d4d8; border-radius:8px; }
                    @media print { body { background:#fff; padding:0; } .card { border:none; } }
                  </style>
                </head>
                <body>
                  <div class="card">
                    <h1>PII Compliance Attestation Certificate</h1>
                    <div class="sub">Issued by SDG Studio · Contains zero raw data rows, passwords, or encryption secrets.</div>
                    <table><tbody>
                """ + rows + """
                    </tbody></table>
                    <div class="seal">
                      <strong>Integrity (""" + esc(integrity.get("signatureMode")) + ")</strong><br/>"
                + "<code>SHA-256: " + esc(integrity.get("canonicalSha256")) + "</code>"
                + (integrity.get("hmacSha256") != null ? "<br/><code>HMAC-SHA256: " + esc(integrity.get("hmacSha256")) + "</code>" : "")
                + """
                    </div>
                  </div>
                </body>
                </html>
                """;
    }

    private static void addKv(StringBuilder sb, String label, Object value) {
        sb.append("<tr><th>").append(HtmlUtils.htmlEscape(label)).append("</th><td><code>")
                .append(esc(value)).append("</code></td></tr>\n");
    }

    private static String esc(Object v) {
        return HtmlUtils.htmlEscape(v != null ? String.valueOf(v) : "—");
    }
}
