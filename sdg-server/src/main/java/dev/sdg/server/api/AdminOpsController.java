package dev.sdg.server.api;

import dev.sdg.core.security.KeyProvider;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.jobs.RunQuotaService;
import dev.sdg.server.security.AuthorizationService;
import dev.sdg.server.security.AwsKmsKeyProvider;
import dev.sdg.server.security.JdbcKeyProvider;
import dev.sdg.server.security.ServerSecretService;
import dev.sdg.server.security.VaultTransitKeyProvider;
import dev.sdg.server.storage.ArtifactRetentionService;
import dev.sdg.server.storage.AuditSiemFormatter;
import dev.sdg.server.storage.AuditStore;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Locale;

/**
 * Day-2 platform administration endpoints ({@code /api/admin/**}): KMS/keyring posture,
 * SIEM audit hash-chain verification &amp; OCSF/CEF export, artifact retention GC,
 * concurrency quotas, and scrubbed diagnostic support bundles.
 */
@RestController
@RequestMapping("/api/admin")
public class AdminOpsController {

    private static final Logger log = LoggerFactory.getLogger(AdminOpsController.class);

    private final AuthorizationService authz;
    private final KeyProvider keyProvider;
    private final ServerSecretService secrets;
    private final AuditStore auditStore;
    private final ArtifactRetentionService retentionService;
    private final RunQuotaService quotaService;
    private final SupportBundleService supportBundleService;
    private final SdgProperties props;
    private final JsonMapper mapper = JsonMapper.builder().build();

    public AdminOpsController(
            AuthorizationService authz,
            KeyProvider keyProvider,
            ServerSecretService secrets,
            AuditStore auditStore,
            ArtifactRetentionService retentionService,
            RunQuotaService quotaService,
            SupportBundleService supportBundleService,
            SdgProperties props
    ) {
        this.authz = authz;
        this.keyProvider = keyProvider;
        this.secrets = secrets;
        this.auditStore = auditStore;
        this.retentionService = retentionService;
        this.quotaService = quotaService;
        this.supportBundleService = supportBundleService;
        this.props = props;
    }

    @GetMapping("/kms/status")
    public OpsDtos.KmsStatus getKmsStatus() {
        authz.requireAppAdmin();
        return buildKmsStatus();
    }

    @PostMapping("/audit/verify")
    public AuditStore.AuditVerificationResult verifyAuditChain() {
        authz.requireAppAdmin();
        return auditStore.verifyChain();
    }

    @GetMapping("/audit/export")
    public ResponseEntity<String> exportAuditLogs(
            @RequestParam(defaultValue = "ocsf") String format,
            @RequestParam(required = false) String since,
            @RequestParam(defaultValue = "1000") int limit
    ) {
        authz.requireAppAdmin();
        Instant sinceInstant = parseSince(since);
        List<AuditStore.AuditChainEntry> entries = auditStore.listChainEntries(sinceInstant, limit);
        String body = AuditSiemFormatter.formatExport(format, entries, mapper);
        String fmt = format == null ? "ocsf" : format.trim().toLowerCase(Locale.ROOT);
        MediaType mediaType = "cef".equals(fmt)
                ? MediaType.parseMediaType("text/plain;charset=UTF-8")
                : MediaType.APPLICATION_JSON;
        String ext = "cef".equals(fmt) ? "cef" : ("ocsf".equals(fmt) ? "ocsf.json" : "json");
        return ResponseEntity.ok()
                .contentType(mediaType)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"sdg-audit." + ext + "\"")
                .body(body);
    }

    @PostMapping("/retention/gc")
    public OpsDtos.RetentionGcReport runRetentionGc(
            @RequestParam(defaultValue = "false") boolean dryRun
    ) {
        authz.requireAppAdmin();
        return retentionService.runGc(dryRun);
    }

    @GetMapping("/retention/status")
    public OpsDtos.RetentionStatus getRetentionStatus() {
        authz.requireAppAdmin();
        return retentionService.getStatus();
    }

    @GetMapping("/ops/quotas")
    public OpsDtos.ConcurrencyQuotaStatus getOpsQuotas() {
        authz.requireAppAdmin();
        return quotaService.getClusterStatus();
    }

    @GetMapping(value = "/support-bundle", produces = "application/zip")
    public void downloadSupportBundle(HttpServletResponse response) throws IOException {
        authz.requireAppAdmin();
        response.setContentType("application/zip");
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"sdg-support-bundle.zip\"");
        supportBundleService.writeSupportBundle(response.getOutputStream(), buildKmsStatus());
    }

    private OpsDtos.KmsStatus buildKmsStatus() {
        String providerName = resolveProviderName();
        String activeKid = null;
        String alg = null;
        try {
            KeyProvider.SigningKey active = keyProvider.activeSigningKey("compliance-attestation");
            if (active != null) {
                activeKid = active.kid();
                alg = active.alg();
            }
        } catch (Exception ex) {
            log.debug("Failed querying active signing key for KMS status: {}", ex.getMessage());
        }

        List<KeyProvider.PublicJwk> keys = List.of();
        try {
            keys = keyProvider.verificationKeys();
        } catch (Exception ex) {
            log.debug("Failed querying verification keys for KMS status: {}", ex.getMessage());
        }
        int totalKeys = keys.size();
        int retiredKeys = (int) keys.stream()
                .filter(k -> KeyProvider.STATUS_VERIFY_ONLY.equals(k.status()))
                .count();

        String vaultAddr = !props.kms().vault().addr().isBlank()
                ? props.kms().vault().addr()
                : props.secrets().vaultAddr();
        String awsRegion = !props.kms().aws().region().isBlank()
                ? props.kms().aws().region()
                : props.secrets().awsRegion();
        boolean dynCreds = props.secrets().isVaultConfigured() || props.secrets().isAwsSecretsConfigured();

        return new OpsDtos.KmsStatus(
                providerName,
                activeKid,
                alg,
                secrets.secretCipher().isEnabled(),
                secrets.activeEncryptionKeyId(),
                totalKeys,
                retiredKeys,
                dynCreds,
                vaultAddr.isBlank() ? null : vaultAddr,
                awsRegion.isBlank() ? null : awsRegion
        );
    }

    private String resolveProviderName() {
        if (keyProvider instanceof VaultTransitKeyProvider) return "vault-transit";
        if (keyProvider instanceof AwsKmsKeyProvider) return "aws-kms";
        if (keyProvider instanceof JdbcKeyProvider) return "jdbc";
        return "local";
    }

    private static Instant parseSince(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String trimmed = raw.trim();
        try {
            return Instant.ofEpochMilli(Long.parseLong(trimmed));
        } catch (NumberFormatException ignored) {
            return Instant.parse(trimmed);
        }
    }
}
