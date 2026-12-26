package dev.sdg.server.compliance;

import dev.sdg.core.config.FpeColumnConfig;
import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.profiler.StatisticalProfile;
import dev.sdg.core.security.KeyProvider;
import dev.sdg.core.security.LocalEd25519KeyProvider;
import dev.sdg.server.ApiDtos;
import dev.sdg.server.GenerationJobService;
import dev.sdg.server.WorkspaceService;
import dev.sdg.server.storage.ContentHashing;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.util.HtmlUtils;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;

/**
 * Generates auditor-ready, asymmetrically signed ({@code EdDSA} / Ed25519 and {@code ES256} /
 * ECDSA P-256) PII compliance attestation certificates for completed generation / Copy &amp; Mask
 * runs and zero-PII statistical profiles.
 *
 * <p>Never includes raw data rows, database passwords, or masking/FPE secrets. Every certificate
 * explicitly declares its {@code protectionClassification} so reversible FPE pseudonymization is
 * never conflated with irreversible GDPR/HIPAA anonymization, never co-signs unverified client
 * profile imports, and signs deterministic sorted-key canonical JSON via {@link KeyProvider}
 * verifiable against {@code /.well-known/jwks.json}.</p>
 */
@Service
public class ComplianceAttestationService {

    public static final int SCHEMA_VERSION = 2;
    public static final String JWKS_PATH = "/.well-known/jwks.json";
    public static final String SIGNING_SCOPE = "compliance-attestation";

    public static final String CLASSIFICATION_PSEUDONYMIZED_REVERSIBLE_FPE = "PSEUDONYMIZED_REVERSIBLE_FPE";
    public static final String CLASSIFICATION_PSEUDONYMIZED_HMAC = "PSEUDONYMIZED_HMAC";
    public static final String CLASSIFICATION_SYNTHETIC_GENERATED = "SYNTHETIC_GENERATED";
    public static final String CLASSIFICATION_ANONYMIZED_ZCDP_PROFILE = "ANONYMIZED_ZCDP_PROFILE";
    public static final String CLASSIFICATION_CLIENT_SELF_ATTESTED_ZCDP = "CLIENT_SELF_ATTESTED_ZCDP";
    public static final String CLASSIFICATION_UNVERIFIED_CLIENT_IMPORT = "UNVERIFIED_CLIENT_IMPORT";

    private static final Set<String> SUPPORTED_ALGORITHMS = Set.of("EdDSA", "ES256");

    private final GenerationJobService jobService;
    private final WorkspaceService workspaceService;
    private final KeyProvider keyProvider;
    private final JsonMapper canonicalMapper = JsonMapper.builder()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
            .build();

    public ComplianceAttestationService(GenerationJobService jobService, WorkspaceService workspaceService) {
        this(jobService, workspaceService, LocalEd25519KeyProvider.ephemeral());
    }

    @Autowired
    public ComplianceAttestationService(
            GenerationJobService jobService,
            WorkspaceService workspaceService,
            KeyProvider keyProvider
    ) {
        this.jobService = jobService;
        this.workspaceService = workspaceService;
        this.keyProvider = Objects.requireNonNull(keyProvider, "keyProvider must not be null");
    }

    public Map<String, Object> buildRunAttestation(String runId) {
        ApiDtos.RunStatusResponse run = jobService.getRun(runId); // enforces RUN_READ
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("attestationId", "att_run_" + run.runId());
        body.put("schemaVersion", SCHEMA_VERSION);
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

        MaskingConfig masking = null;
        try {
            ProjectConfig cfg = workspaceService.getConfig(run.workspace());
            masking = cfg != null ? cfg.getMasking() : null;
            body.put("configuredMaskingPolicies", summarizeMaskingPolicies(masking));
        } catch (Exception ignored) {
            body.put("configuredMaskingPolicies", List.of());
        }

        String classification = classifyRunProtection(run, masking);
        body.put("protectionClassification", classification);
        body.put("protectionPostureNotice", postureNotice(classification));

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
        if (profile != null && profile.privacyEnvelope() != null) {
            privacy.put("trustTier", profile.privacyEnvelope().trustTier().name());
            privacy.put("algorithmVersion", profile.privacyEnvelope().algorithmVersion());
        }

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

        String classification = classifyProfileProtection(profile);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("attestationId", "att_prof_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12));
        body.put("schemaVersion", SCHEMA_VERSION);
        body.put("kind", "ZERO_PII_PROFILE");
        body.put("generatedAt", Instant.now().toString());
        body.put("project", safe);
        body.put("sourceKind", profile != null ? profile.sourceKind() : "UNKNOWN");
        body.put("dialect", profile != null ? profile.dialect() : "UNKNOWN");
        body.put("tablesProfiled", profile != null ? profile.tables().size() : 0);
        body.put("rawRowsRetained", 0);
        body.put("protectionClassification", classification);
        body.put("protectionPostureNotice", postureNotice(classification));
        body.put("privacy", privacy);
        body.put("piiFindings", findings);
        if (CLASSIFICATION_ANONYMIZED_ZCDP_PROFILE.equals(classification)) {
            return seal(body);
        }
        return unsignedCertificate(body);
    }

    /**
     * Verifies a sealed v2 compliance attestation certificate's canonical SHA-256 digest and
     * asymmetric {@code EdDSA} or {@code ES256} signature against the configured
     * {@link KeyProvider} (including retained {@code verify-only} rotated keys) with strict JWK
     * {@code kty}/{@code crv}/{@code alg} binding.
     */
    public boolean verifyAttestation(Map<String, Object> attestation) {
        if (attestation == null || !(attestation.get("integrity") instanceof Map<?, ?> integrity)
                || Boolean.FALSE.equals(integrity.get("signed"))) {
            return false;
        }
        String algorithm = asNonBlankString(integrity.get("algorithm"));
        String kid = asNonBlankString(integrity.get("kid"));
        String recordedSha256 = asNonBlankString(integrity.get("canonicalSha256"));
        String signatureB64Url = asNonBlankString(integrity.get("signature"));
        if (algorithm == null || !SUPPORTED_ALGORITHMS.contains(algorithm)
                || kid == null || recordedSha256 == null || signatureB64Url == null) {
            return false;
        }
        KeyProvider.PublicJwk matchingJwk = keyProvider.verificationKeys().stream()
                .filter(jwk -> jwk != null && kid.equals(jwk.kid()))
                .findFirst().orElse(null);
        if (matchingJwk == null || !matchesJwkAlgorithm(algorithm, matchingJwk)) {
            return false;
        }
        Map<String, Object> bodyWithoutIntegrity = new LinkedHashMap<>(attestation);
        bodyWithoutIntegrity.remove("integrity");
        String canonicalJson = canonicalMapper.writeValueAsString(bodyWithoutIntegrity);
        byte[] canonicalBytes = canonicalJson.getBytes(StandardCharsets.UTF_8);
        String actualSha256 = ContentHashing.sha256Hex(canonicalJson);
        if (!MessageDigest.isEqual(actualSha256.getBytes(StandardCharsets.UTF_8),
                recordedSha256.getBytes(StandardCharsets.UTF_8))) {
            return false;
        }
        try {
            return keyProvider.verify(kid, canonicalBytes, Base64.getUrlDecoder().decode(signatureB64Url));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private Map<String, Object> seal(Map<String, Object> body) {
        KeyProvider.SigningKey activeKey = keyProvider.activeSigningKey(SIGNING_SCOPE);
        if (activeKey == null || !SUPPORTED_ALGORITHMS.contains(activeKey.alg())) {
            throw new IllegalStateException("Unsupported attestation signing algorithm: "
                    + (activeKey != null ? activeKey.alg() : "null"));
        }
        String canonicalJson = canonicalMapper.writeValueAsString(body);
        byte[] canonicalBytes = canonicalJson.getBytes(StandardCharsets.UTF_8);
        String sha256 = ContentHashing.sha256Hex(canonicalJson);
        byte[] signatureBytes = keyProvider.sign(activeKey.kid(), canonicalBytes);
        String signatureB64Url = Base64.getUrlEncoder().withoutPadding().encodeToString(signatureBytes);

        Map<String, Object> sealed = new LinkedHashMap<>(body);
        Map<String, Object> integrity = new LinkedHashMap<>();
        integrity.put("algorithm", activeKey.alg());
        integrity.put("kid", activeKey.kid());
        integrity.put("canonicalSha256", sha256);
        integrity.put("signature", signatureB64Url);
        integrity.put("jwksPath", JWKS_PATH);
        sealed.put("integrity", integrity);
        return sealed;
    }

    private Map<String, Object> unsignedCertificate(Map<String, Object> body) {
        String canonicalJson = canonicalMapper.writeValueAsString(body);
        String sha256 = ContentHashing.sha256Hex(canonicalJson);

        Map<String, Object> cert = new LinkedHashMap<>(body);
        Map<String, Object> integrity = new LinkedHashMap<>();
        integrity.put("signed", false);
        integrity.put("canonicalSha256", sha256);
        integrity.put("notice", "Unverified client import; not co-signed by server key.");
        cert.put("integrity", integrity);
        return cert;
    }

    private static boolean matchesJwkAlgorithm(String algorithm, KeyProvider.PublicJwk jwk) {
        return switch (algorithm) {
            case "EdDSA" -> "EdDSA".equals(jwk.alg()) && "OKP".equals(jwk.kty()) && "Ed25519".equals(jwk.crv());
            case "ES256" -> "ES256".equals(jwk.alg()) && "EC".equals(jwk.kty()) && "P-256".equals(jwk.crv());
            default -> false;
        };
    }

    private static String classifyRunProtection(ApiDtos.RunStatusResponse run, MaskingConfig masking) {
        if (run.copyMaskAudit() == null) return CLASSIFICATION_SYNTHETIC_GENERATED;
        return hasFpePolicy(masking) ? CLASSIFICATION_PSEUDONYMIZED_REVERSIBLE_FPE : CLASSIFICATION_PSEUDONYMIZED_HMAC;
    }

    private static String classifyProfileProtection(StatisticalProfile profile) {
        if (profile == null || profile.privacy() == null) {
            return CLASSIFICATION_UNVERIFIED_CLIENT_IMPORT;
        }
        StatisticalProfile.PrivacyProfileEnvelope env = profile.privacyEnvelope();
        if (env == null
                || env.trustTier() == StatisticalProfile.PrivacyTrustTier.UNVERIFIED_CLIENT_IMPORT
                || env.trustTier() == StatisticalProfile.PrivacyTrustTier.NON_DP_SUMMARY) {
            return CLASSIFICATION_UNVERIFIED_CLIENT_IMPORT;
        }
        StatisticalProfile.PrivacySettings p = profile.privacy();
        boolean dpActive = p.differentialPrivacyEnabled() && p.epsilon() != null
                && Double.isFinite(p.epsilon()) && p.epsilon() > 0.0;
        boolean validPrivacyControls = dpActive && p.suppressPiiHistograms() && p.kAnonymityThreshold() >= 2;
        if (env.trustTier() == StatisticalProfile.PrivacyTrustTier.CLIENT_SELF_ATTESTED_ZCDP) {
            return validPrivacyControls ? CLASSIFICATION_CLIENT_SELF_ATTESTED_ZCDP : CLASSIFICATION_UNVERIFIED_CLIENT_IMPORT;
        }
        if (env.trustTier() == StatisticalProfile.PrivacyTrustTier.SERVER_ENFORCED_ZCDP) {
            String src = profile.sourceKind();
            boolean trustedSource = src != null && !src.isBlank()
                    && !"UNKNOWN".equalsIgnoreCase(src) && !"CLIENT_IMPORT".equalsIgnoreCase(src)
                    && !"BROWSER_WASM".equalsIgnoreCase(src);
            if (env.zcdpReceipt() != null && validPrivacyControls && trustedSource) {
                return CLASSIFICATION_ANONYMIZED_ZCDP_PROFILE;
            }
        }
        return CLASSIFICATION_UNVERIFIED_CLIENT_IMPORT;
    }

    private static boolean hasFpePolicy(MaskingConfig masking) {
        if (masking == null || masking.getTables() == null) return false;
        for (Map<String, DataMasker.MaskStrategy> tableCols : masking.getTables().values()) {
            if (tableCols == null) continue;
            for (DataMasker.MaskStrategy strategy : tableCols.values()) {
                if (strategy != null && DataMasker.isFpe(strategy)) return true;
            }
        }
        return false;
    }

    private static String postureNotice(String classification) {
        return switch (classification) {
            case CLASSIFICATION_PSEUDONYMIZED_REVERSIBLE_FPE ->
                    "Reversible format-preserving encryption (pseudonymization under GDPR Art. 4(5)); "
                            + "NOT equivalent to irreversible GDPR/HIPAA anonymization while encryption keys exist.";
            case CLASSIFICATION_PSEUDONYMIZED_HMAC ->
                    "Keyed HMAC pseudonymization; NOT equivalent to irreversible anonymization while "
                            + "masking secrets or linkable mappings remain accessible.";
            case CLASSIFICATION_SYNTHETIC_GENERATED ->
                    "Synthetically generated from schema/rules with zero copied production rows.";
            case CLASSIFICATION_ANONYMIZED_ZCDP_PROFILE ->
                    "Zero-PII statistical profile with differential privacy, k-anonymity suppression, "
                            + "and PII histogram suppression.";
            case CLASSIFICATION_CLIENT_SELF_ATTESTED_ZCDP ->
                    "Client-self-attested zCDP statistical profile; differential privacy execution "
                            + "occurred outside the server trust boundary and is not co-signed by the server.";
            default ->
                    "Client-supplied or non-differentially-private statistical profile; anonymization "
                            + "guarantees are not server-verified.";
        };
    }

    private static String asNonBlankString(Object value) {
        if (value instanceof String s && !s.isBlank()) {
            return s;
        }
        return null;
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
        if (cert.get("protectionClassification") != null) {
            sb.append("- **Protection Classification:** `").append(cert.get("protectionClassification")).append("`\n");
        }
        if (cert.get("protectionPostureNotice") != null) {
            sb.append("- **Protection Posture Notice:** ").append(cert.get("protectionPostureNotice")).append("\n");
        }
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
            if (Boolean.FALSE.equals(integrity.get("signed"))) {
                sb.append("- **Status:** `Not server-signed`\n");
                if (integrity.get("notice") != null) {
                    sb.append("- **Notice:** ").append(integrity.get("notice")).append("\n");
                }
            } else {
                Object alg = integrity.get("algorithm");
                sb.append("- **Algorithm:** `").append(alg != null ? alg : "—").append("`\n");
                if (integrity.get("kid") != null) {
                    sb.append("- **Key ID (kid):** `").append(integrity.get("kid")).append("`\n");
                }
            }
            sb.append("- **Canonical SHA-256:** `").append(integrity.get("canonicalSha256")).append("`\n");
            if (integrity.get("signature") != null) {
                sb.append("- **Signature:** `").append(integrity.get("signature")).append("`\n");
            }
            if (integrity.get("jwksPath") != null) {
                sb.append("- **JWKS Path:** `").append(integrity.get("jwksPath")).append("`\n");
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
        if (cert.get("protectionClassification") != null) {
            addKv(rows, "Protection Classification", cert.get("protectionClassification"));
        }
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
        boolean unsigned = Boolean.FALSE.equals(integrity.get("signed"));
        String integrityLabel = unsigned ? "Not server-signed" : esc(integrity.get("algorithm"));
        StringBuilder sealDetails = new StringBuilder();
        sealDetails.append("<code>SHA-256: ").append(esc(integrity.get("canonicalSha256"))).append("</code>");
        if (unsigned && integrity.get("notice") != null) {
            sealDetails.append("<br/><code>Notice: ").append(esc(integrity.get("notice"))).append("</code>");
        }
        if (integrity.get("kid") != null) {
            sealDetails.append("<br/><code>Key ID: ").append(esc(integrity.get("kid"))).append("</code>");
        }
        if (integrity.get("signature") != null) {
            sealDetails.append("<br/><code>Signature: ").append(esc(integrity.get("signature"))).append("</code>");
        }
        if (integrity.get("jwksPath") != null) {
            sealDetails.append("<br/><code>JWKS: ").append(esc(integrity.get("jwksPath"))).append("</code>");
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
                      <strong>Integrity (""" + integrityLabel + ")</strong><br/>"
                + sealDetails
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
