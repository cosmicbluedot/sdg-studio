package dev.sdg.server.jobs;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.security.SecretCipher;
import dev.sdg.server.ApiDtos;
import dev.sdg.server.SdgProperties;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Serializes and encrypts deferred generation and Copy &amp; Mask request payloads stored in
 * {@code sdg_runs.deferred_request_json} while a run awaits four-eyes approval.
 *
 * <p>Fails closed if a deferred request includes literal plaintext passwords/secrets while
 * {@link SecretCipher} encryption at rest is disabled ({@code SDG_ENCRYPTION_KEY} unset).</p>
 */
public final class DeferredRunPayloadCodec {

    private static final List<String> NAMED_SECRET_PREFIXES = List.of(
            "env:", "file:", "vault:", "aws-sm:", "rds-iam:", "vault-db:");

    public record DeferredEnvelope(
            String kind,
            ApiDtos.GenerateRequest generateRequest,
            ApiDtos.CopyMaskRequest copyMaskRequest
    ) {}

    private final SecretCipher cipher;
    private final JsonMapper mapper = JsonMapper.builder()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .build();

    public DeferredRunPayloadCodec(SecretCipher cipher) {
        this.cipher = cipher != null ? cipher : SecretCipher.noop();
    }

    public String encodeGeneration(String runId, ApiDtos.GenerateRequest req) {
        String aad = aadFor(runId);
        Map<String, ApiDtos.JdbcTargetSpec> protectedTargets = null;
        if (req.jdbcTargets() != null && !req.jdbcTargets().isEmpty()) {
            protectedTargets = new LinkedHashMap<>();
            for (Map.Entry<String, ApiDtos.JdbcTargetSpec> e : req.jdbcTargets().entrySet()) {
                ApiDtos.JdbcTargetSpec s = e.getValue();
                if (s == null) {
                    protectedTargets.put(e.getKey(), null);
                    continue;
                }
                protectedTargets.put(e.getKey(), new ApiDtos.JdbcTargetSpec(
                        s.jdbcUrl(), s.username(), protectSecret(s.password(), aad, "jdbcTargets[" + e.getKey() + "].password"),
                        s.loadMode(), s.allowProdOverride(), s.bulkLoadMode(),
                        s.allowLocalInfile(), s.provisionMissingTables()
                ));
            }
        }
        ApiDtos.GenerateRequest sanitized = new ApiDtos.GenerateRequest(
                req.formats(), req.seedOverride(), req.jdbcUrl(), req.username(),
                protectSecret(req.password(), aad, "password"),
                req.loadMode(), req.allowProdOverride(), req.introspectLive(), req.schemas(),
                protectedTargets, req.subsetTables(), req.includeChildTables(), req.bulkLoadMode(),
                req.allowLocalInfile(), req.generateBulkScripts(), req.provisionMissingTables(),
                req.workers(), req.parquetCompression(), req.parquetLogicalTypes(), req.noManifest(),
                req.chaosConfig(), false, null
        );
        return mapper.writeValueAsString(new DeferredEnvelope("GENERATE", sanitized, null));
    }

    public String encodeCopyMask(String runId, ApiDtos.CopyMaskRequest req) {
        String aad = aadFor(runId);
        ApiDtos.CopyMaskRequest sanitized = new ApiDtos.CopyMaskRequest(
                req.sourceDataSourceId(), req.sourceJdbcUrl(), req.sourceUsername(),
                protectSecret(req.sourcePassword(), aad, "sourcePassword"),
                req.sourceDialect(), req.targetJdbcUrl(), req.targetUsername(),
                protectSecret(req.targetPassword(), aad, "targetPassword"),
                req.targetLoadMode(), req.allowProdOverride(), req.allowSameDatabase(),
                req.fkMode(), req.revalidateConstraints(), req.preserveSourceIds(), req.formats(),
                req.seed(), protectSecret(req.maskSecret(), aad, "maskSecret"),
                req.maxRowsPerTable(), req.batchCommitSize(), req.parallelism(),
                req.includedTables(), req.tableWhereClauses(), req.tableRowLimits(), req.masksByTable(),
                req.subset(), req.fpeOptions(), req.bulkLoadMode(), req.allowLocalInfile(),
                req.generateBulkScripts(), req.executionMode(), req.resume(), req.resumeRunId(),
                req.incrementalColumn(), req.since(), false, null, req.queryTimeoutSeconds()
        );
        return mapper.writeValueAsString(new DeferredEnvelope("COPY_MASK", null, sanitized));
    }

    public DeferredEnvelope decode(String runId, String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            throw new IllegalStateException("Deferred run request payload is missing for run " + runId);
        }
        DeferredEnvelope env = mapper.readValue(rawJson, DeferredEnvelope.class);
        String aad = aadFor(runId);
        if ("GENERATE".equals(env.kind()) && env.generateRequest() != null) {
            ApiDtos.GenerateRequest req = env.generateRequest();
            Map<String, ApiDtos.JdbcTargetSpec> targets = null;
            if (req.jdbcTargets() != null) {
                targets = new LinkedHashMap<>();
                for (Map.Entry<String, ApiDtos.JdbcTargetSpec> e : req.jdbcTargets().entrySet()) {
                    ApiDtos.JdbcTargetSpec s = e.getValue();
                    targets.put(e.getKey(), s == null ? null : new ApiDtos.JdbcTargetSpec(
                            s.jdbcUrl(), s.username(), unprotectSecret(s.password(), aad),
                            s.loadMode(), s.allowProdOverride(), s.bulkLoadMode(),
                            s.allowLocalInfile(), s.provisionMissingTables()
                    ));
                }
            }
            return new DeferredEnvelope("GENERATE", new ApiDtos.GenerateRequest(
                    req.formats(), req.seedOverride(), req.jdbcUrl(), req.username(),
                    unprotectSecret(req.password(), aad),
                    req.loadMode(), req.allowProdOverride(), req.introspectLive(), req.schemas(),
                    targets, req.subsetTables(), req.includeChildTables(), req.bulkLoadMode(),
                    req.allowLocalInfile(), req.generateBulkScripts(), req.provisionMissingTables(),
                    req.workers(), req.parquetCompression(), req.parquetLogicalTypes(), req.noManifest(),
                    req.chaosConfig(), false, null
            ), null);
        }
        if ("COPY_MASK".equals(env.kind()) && env.copyMaskRequest() != null) {
            ApiDtos.CopyMaskRequest req = env.copyMaskRequest();
            return new DeferredEnvelope("COPY_MASK", null, new ApiDtos.CopyMaskRequest(
                    req.sourceDataSourceId(), req.sourceJdbcUrl(), req.sourceUsername(),
                    unprotectSecret(req.sourcePassword(), aad),
                    req.sourceDialect(), req.targetJdbcUrl(), req.targetUsername(),
                    unprotectSecret(req.targetPassword(), aad),
                    req.targetLoadMode(), req.allowProdOverride(), req.allowSameDatabase(),
                    req.fkMode(), req.revalidateConstraints(), req.preserveSourceIds(), req.formats(),
                    req.seed(), unprotectSecret(req.maskSecret(), aad),
                    req.maxRowsPerTable(), req.batchCommitSize(), req.parallelism(),
                    req.includedTables(), req.tableWhereClauses(), req.tableRowLimits(), req.masksByTable(),
                    req.subset(), req.fpeOptions(), req.bulkLoadMode(), req.allowLocalInfile(),
                    req.generateBulkScripts(), req.executionMode(), req.resume(), req.resumeRunId(),
                    req.incrementalColumn(), req.since(), false, null, req.queryTimeoutSeconds()
            ));
        }
        throw new IllegalStateException("Unsupported deferred run envelope kind for run " + runId);
    }

    private String protectSecret(String raw, String aad, String fieldName) {
        if (raw == null || raw.isBlank()) {
            return raw;
        }
        if (isNamedSecretRef(raw) || SecretCipher.isEncrypted(raw)) {
            return raw;
        }
        if (!cipher.isEnabled()) {
            throw new IllegalArgumentException(
                    "Deferred approval run cannot store literal '" + fieldName
                            + "' without SDG_ENCRYPTION_KEY configured. Set SDG_ENCRYPTION_KEY or use a named secret reference (env:, file:, vault:, aws-sm:, rds-iam:, vault-db:).");
        }
        return cipher.encrypt(raw, aad);
    }

    private String unprotectSecret(String stored, String aad) {
        if (stored == null || !SecretCipher.isEncrypted(stored)) {
            return stored;
        }
        return cipher.decrypt(stored, aad);
    }

    static boolean isNamedSecretRef(String val) {
        String lower = val.trim().toLowerCase(Locale.ROOT);
        for (String prefix : NAMED_SECRET_PREFIXES) {
            if (lower.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    public static boolean isApprovalRequiredForGeneration(
            SdgProperties props, ProjectConfig cfg, ApiDtos.GenerateRequest req
    ) {
        if (req != null && Boolean.TRUE.equals(req.requireApproval())) {
            return true;
        }
        if (props != null && props.approval().isRequiredForProd() && req != null) {
            if (Boolean.TRUE.equals(req.allowProdOverride())) return true;
            if (matchesProtectedPattern(req.jdbcUrl(), cfg)) return true;
            if (req.jdbcTargets() != null) {
                for (ApiDtos.JdbcTargetSpec spec : req.jdbcTargets().values()) {
                    if (spec != null && (Boolean.TRUE.equals(spec.allowProdOverride())
                            || matchesProtectedPattern(spec.jdbcUrl(), cfg))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    public static boolean isApprovalRequiredForCopyMask(
            SdgProperties props, ProjectConfig cfg, ApiDtos.CopyMaskRequest req
    ) {
        if (req != null && Boolean.TRUE.equals(req.requireApproval())) {
            return true;
        }
        if (props != null && props.approval().isRequiredForCopyMask()) {
            return true;
        }
        if (props != null && props.approval().isRequiredForProd() && req != null) {
            return Boolean.TRUE.equals(req.allowProdOverride())
                    || matchesProtectedPattern(req.targetJdbcUrl(), cfg);
        }
        return false;
    }

    private static boolean matchesProtectedPattern(String jdbcUrl, ProjectConfig cfg) {
        if (jdbcUrl == null || jdbcUrl.isBlank() || cfg == null || cfg.getProtectedHostPatterns() == null) {
            return false;
        }
        for (String regex : cfg.getProtectedHostPatterns()) {
            if (regex != null && !regex.isBlank() && Pattern.compile(regex).matcher(jdbcUrl).matches()) {
                return true;
            }
        }
        return false;
    }

    private static String aadFor(String runId) {
        return "deferred-run:" + runId;
    }
}
