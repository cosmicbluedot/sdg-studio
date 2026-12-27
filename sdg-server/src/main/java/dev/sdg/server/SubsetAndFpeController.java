package dev.sdg.server;

import dev.sdg.core.config.FpeColumnConfig;
import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.SubsetConfig;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.generator.FormatPreservingCipher;
import dev.sdg.core.generator.RegulatoryIdGenerator;
import dev.sdg.core.planner.SubsetGraphPlanner;
import dev.sdg.core.security.JdbcSecurityValidator;
import dev.sdg.exporters.RelationalSubsetResolver;
import dev.sdg.server.security.Permission;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.sql.Connection;
import java.util.*;

/**
 * REST endpoints for Phase 3 Smart Relational Subsetting (static graph plan &amp; live read-only
 * row-count estimate returning zero raw PKs/rows) and in-memory deterministic FPE round-trip preview.
 */
@RestController
@RequestMapping("/api/v1/projects/{name}")
public class SubsetAndFpeController {

    private static final int MAX_PREVIEW_SAMPLES = 50;

    private final WorkspaceService workspaceService;
    private final LiveDatabaseService liveDatabaseService;

    public SubsetAndFpeController(WorkspaceService workspaceService, LiveDatabaseService liveDatabaseService) {
        this.workspaceService = workspaceService;
        this.liveDatabaseService = liveDatabaseService;
    }

    public record SubsetPlanRequest(
            SubsetConfig subset,
            String dataSourceId,
            ProjectConfig configOverride
    ) {}

    public record SubsetEstimateRequest(
            String sourceJdbcUrl,
            String sourceUsername,
            String sourcePassword,
            DialectId sourceDialect,
            String sourceDataSourceId,
            Long seed,
            SubsetConfig subset,
            ProjectConfig configOverride
    ) {
        public SubsetEstimateRequest(
                String sourceJdbcUrl, String sourceUsername, String sourcePassword,
                DialectType sourceDialect, String sourceDataSourceId, Long seed,
                SubsetConfig subset, ProjectConfig configOverride
        ) {
            this(sourceJdbcUrl, sourceUsername, sourcePassword,
                    sourceDialect != null ? DialectId.from(sourceDialect) : null,
                    sourceDataSourceId, seed, subset, configOverride);
        }
    }

    public record FpePreviewRequest(
            DataMasker.MaskStrategy strategy,
            FpeColumnConfig fpeConfig,
            List<String> samples,
            Long seed,
            String maskSecret
    ) {}

    public record FpePreviewRow(
            String original,
            String masked,
            String decrypted,
            boolean formatPreserved,
            boolean roundTripOk,
            Boolean luhnValid,
            Boolean ibanValid
    ) {}

    public record FpePreviewResponse(
            DataMasker.MaskStrategy strategy,
            String effectiveTweak,
            boolean reversible,
            boolean collisionFreeInSample,
            List<FpePreviewRow> rows
    ) {}

    /** Computes the static two-phase subset traversal plan without connecting to any database. */
    @PostMapping("/subset/plan")
    public SubsetGraphPlanner.StaticSubsetPlan planSubset(
            @PathVariable String name,
            @RequestBody SubsetPlanRequest req
    ) throws IOException {
        if (req == null || req.subset() == null) {
            throw new IllegalArgumentException("Subset configuration is required");
        }
        WorkspaceService.WorkspaceContext ctx = workspaceService.loadWorkspaceContext(
                name, req.configOverride(), Permission.PROJECT_READ
        );
        return SubsetGraphPlanner.plan(ctx.schema(), ctx.effectiveConfig(), req.subset(), req.dataSourceId());
    }

    /** Executes a live read-only subset key resolution and returns aggregate row counts only (zero raw keys). */
    @PostMapping("/subset/estimate")
    public RelationalSubsetResolver.SubsetEstimate estimateSubset(
            @PathVariable String name,
            @RequestBody SubsetEstimateRequest req
    ) throws Exception {
        if (req == null || req.sourceJdbcUrl() == null || req.sourceJdbcUrl().isBlank()) {
            throw new IllegalArgumentException("sourceJdbcUrl is required");
        }
        if (req.subset() == null || req.subset().getAnchorTable() == null || req.subset().getAnchorTable().isBlank()) {
            throw new IllegalArgumentException("subset.anchorTable is required");
        }
        JdbcSecurityValidator.validateJdbcUrl(req.sourceJdbcUrl());

        WorkspaceService.WorkspaceContext ctx = workspaceService.loadWorkspaceContext(
                name, req.configOverride(), Permission.RUN_COPY_MASK_EXECUTE
        );
        ProjectConfig cfg = ctx.effectiveConfig();
        MaskingConfig savedMask = cfg.getMasking();
        long seed = req.seed() != null
                ? req.seed()
                : (req.subset().getSeed() != null ? req.subset().getSeed()
                : (savedMask != null && savedMask.getSeed() != null ? savedMask.getSeed() : cfg.getSeed()));
        DialectId dialect = req.sourceDialect() != null
                ? req.sourceDialect()
                : DialectRegistry.detectDialectIdFromJdbcUrl(req.sourceJdbcUrl());

        try (Connection conn = liveDatabaseService.openValidatedConnection(
                req.sourceJdbcUrl(), req.sourceUsername(), req.sourcePassword())) {
            RelationalSubsetResolver.ResolvedSubset resolved = new RelationalSubsetResolver().resolveForDialect(
                    conn, dialect, ctx.schema(), cfg, req.subset(), req.sourceDataSourceId(), seed
            );
            return resolved.toEstimate();
        }
    }

    /** Previews deterministic FPE (or any masking strategy) on up to 50 sample strings strictly in memory. */
    @PostMapping("/mask/fpe-preview")
    public FpePreviewResponse previewFpe(
            @PathVariable String name,
            @RequestBody FpePreviewRequest req
    ) throws IOException {
        if (req == null || req.strategy() == null) {
            throw new IllegalArgumentException("Masking strategy is required");
        }
        WorkspaceService.WorkspaceContext ctx = workspaceService.loadWorkspaceContext(
                name, null, Permission.PROJECT_READ
        );
        ProjectConfig cfg = ctx.savedConfig();
        MaskingConfig savedMask = cfg.getMasking();
        long seed = req.seed() != null
                ? req.seed()
                : (savedMask != null && savedMask.getSeed() != null ? savedMask.getSeed() : cfg.getSeed());
        DataMasker masker = new DataMasker(seed, Locale.forLanguageTag(cfg.getLocale()), req.maskSecret());

        boolean reversible = DataMasker.isFpe(req.strategy());
        String effectiveTweak = reversible
                ? FormatPreservingCipher.effectiveTweak(req.fpeConfig(), req.strategy().name())
                : null;

        List<String> inputs = req.samples() == null ? List.of()
                : req.samples().stream().limit(MAX_PREVIEW_SAMPLES).toList();
        List<FpePreviewRow> rows = new ArrayList<>(inputs.size());
        Map<String, String> distinctMaskedToOriginal = new HashMap<>();
        boolean collisionFree = true;

        for (String orig : inputs) {
            if (orig == null) continue;
            Object maskedObj = masker.maskValue(orig, null, req.strategy(), req.fpeConfig());
            String masked = maskedObj != null ? maskedObj.toString() : null;
            String decrypted = null;
            boolean roundTripOk = false;
            if (reversible && masked != null) {
                Object decObj = masker.unmaskValue(maskedObj, req.strategy(), req.fpeConfig());
                decrypted = decObj != null ? decObj.toString() : null;
                roundTripOk = orig.equals(decrypted);
            }
            boolean fmtOk = masked != null && sameCharClassShape(orig, masked);
            Boolean luhn = (req.strategy() == DataMasker.MaskStrategy.FPE_CREDIT_CARD && masked != null)
                    ? RegulatoryIdGenerator.isValidLuhn(masked.replaceAll("[^0-9]", ""))
                    : null;
            Boolean iban = (req.strategy() == DataMasker.MaskStrategy.FPE_IBAN && masked != null)
                    ? RegulatoryIdGenerator.isValidIban(masked)
                    : null;

            if (masked != null) {
                String prev = distinctMaskedToOriginal.putIfAbsent(masked, orig);
                if (prev != null && !prev.equals(orig)) {
                    collisionFree = false;
                }
            }
            rows.add(new FpePreviewRow(orig, masked, decrypted, fmtOk, roundTripOk, luhn, iban));
        }

        return new FpePreviewResponse(req.strategy(), effectiveTweak, reversible, collisionFree, rows);
    }

    private static boolean sameCharClassShape(String a, String b) {
        if (a.length() != b.length()) return false;
        for (int i = 0; i < a.length(); i++) {
            char ca = a.charAt(i);
            char cb = b.charAt(i);
            if (charClass(ca) != charClass(cb)) return false;
            if (charClass(ca) == 0 && ca != cb) return false;
        }
        return true;
    }

    private static int charClass(char c) {
        if (c >= '0' && c <= '9') return 1;
        if (c >= 'A' && c <= 'Z') return 2;
        if (c >= 'a' && c <= 'z') return 3;
        return 0;
    }
}
