package dev.sdg.server;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ValidationIssue;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.parser.JdbcSchemaIntrospector;
import dev.sdg.core.profiler.CsvProfileExtractor;
import dev.sdg.core.profiler.PiiClassifier;
import dev.sdg.core.profiler.ProfileApplier;
import dev.sdg.core.profiler.StatisticalProfile;
import dev.sdg.core.profiler.ZeroPiiJdbcProfiler;
import dev.sdg.core.schema.SchemaDiff;
import dev.sdg.core.schema.SchemaDriftAnalyzer;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.security.JdbcSecurityValidator;
import dev.sdg.server.security.Permission;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.sql.Connection;
import java.util.*;

/**
 * REST endpoints for Phase 2 Zero-PII profiling (live JDBC, streaming CSV, air-gapped
 * {@code profile.json} import), hybrid Auto-PII scanning &amp; rule application, and schema drift
 * impact analysis / draft-only auto-healing.
 * <p>
 * All endpoints default to non-mutating draft responses (never persisting raw uploaded CSVs or
 * silently overwriting saved workspace YAML unless {@code save=true} is explicitly passed).
 */
@RestController
@RequestMapping("/api/v1/projects/{name}")
public class ProfilerController {

    private static final Logger log = LoggerFactory.getLogger(ProfilerController.class);

    private final WorkspaceService workspaceService;
    private final LiveDatabaseService liveDatabaseService;
    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    public ProfilerController(WorkspaceService workspaceService, LiveDatabaseService liveDatabaseService) {
        this.workspaceService = workspaceService;
        this.liveDatabaseService = liveDatabaseService;
    }

    public record JdbcProfileRequest(
            ApiDtos.DbConnectionRequest connection,
            StatisticalProfile.PrivacySettings privacy,
            ProfileApplier.ApplyOptions options,
            ProjectConfig configOverride,
            Boolean save
    ) {}

    public record ImportProfileRequest(
            StatisticalProfile profile,
            ProfileApplier.ApplyOptions options,
            ProjectConfig configOverride
    ) {}

    public record ProfileResponse(
            StatisticalProfile profile,
            ProfileApplier.ApplyProfileResult applyResult,
            boolean saved
    ) {}

    public record PiiScanResponse(
            List<StatisticalProfile.PiiFinding> findings
    ) {}

    public record ApplyPiiRequest(
            ProjectConfig config,
            List<StatisticalProfile.PiiFinding> findings,
            Boolean applyGenerationRules,
            Boolean applyMaskingPolicy,
            Boolean overwriteExisting
    ) {}

    public record AutoPiiResponse(
            ProjectConfig config,
            int generationRulesAdded,
            int maskingRulesAdded,
            List<String> details,
            List<ValidationIssue> issues
    ) {}

    public record DriftImpactRequest(
            SchemaDiff diff,
            ProjectConfig config
    ) {}

    public record DriftHealRequest(
            ProjectConfig config
    ) {}

    @PostMapping("/profile/jdbc")
    public ProfileResponse profileJdbc(
            @PathVariable String name,
            @RequestBody JdbcProfileRequest req
    ) throws Exception {
        if (req == null || req.connection() == null || req.connection().jdbcUrl() == null || req.connection().jdbcUrl().isBlank()) {
            throw new IllegalArgumentException("JDBC connection details are required");
        }
        ApiDtos.DbConnectionRequest connReq = req.connection();
        JdbcSecurityValidator.validateJdbcUrl(connReq.jdbcUrl());

        WorkspaceService.WorkspaceContext ctx = workspaceService.loadWorkspaceContext(
                name, req.configOverride(), Permission.SCHEMA_EDIT
        );
        DialectId effectiveDialect = connReq.dialect() != null
                ? connReq.dialect()
                : DialectRegistry.detectDialectIdFromJdbcUrl(connReq.jdbcUrl());
        StatisticalProfile.PrivacySettings privacy = normalizeForServerProfiling(req.privacy());

        SchemaModel introspected;
        StatisticalProfile profile;
        try (Connection conn = liveDatabaseService.openValidatedConnection(connReq.jdbcUrl(), connReq.username(), connReq.password())) {
            introspected = new JdbcSchemaIntrospector().introspect(
                    conn, effectiveDialect, connReq.schemas(), connReq.includeTables()
            );
            if (!ctx.savedConfig().getDataSources().isEmpty()
                    && connReq.dataSourceId() != null && !connReq.dataSourceId().isBlank()) {
                introspected = introspected.withDataSource(connReq.dataSourceId());
            }
            profile = new ZeroPiiJdbcProfiler().profileSchema(conn, introspected, privacy);
        }

        SchemaModel applySchema = ctx.schema().tableCount() > 0 ? ctx.schema() : introspected;
        ProfileApplier.ApplyProfileResult applied = ProfileApplier.apply(
                ctx.effectiveConfig(), applySchema, profile, req.options()
        );
        boolean saved = false;
        if (Boolean.TRUE.equals(req.save())) {
            workspaceService.saveConfig(ctx.safeName(), applied.updatedConfig());
            saved = true;
        }
        return new ProfileResponse(profile, applied, saved);
    }

    @PostMapping(value = "/profile/csv", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ProfileResponse profileCsv(
            @PathVariable String name,
            @RequestParam("files") List<MultipartFile> files,
            @RequestParam(value = "table", required = false) String table,
            @RequestParam(value = "privacy", required = false) String privacyJson,
            @RequestParam(value = "options", required = false) String optionsJson,
            @RequestParam(value = "config", required = false) String configJson
    ) throws IOException {
        if (files == null || files.isEmpty()) {
            throw new IllegalArgumentException("Upload at least one CSV file");
        }
        ProjectConfig draftOverride = (configJson != null && !configJson.isBlank())
                ? jsonMapper.readValue(configJson, ProjectConfig.class)
                : null;
        WorkspaceService.WorkspaceContext ctx = workspaceService.loadWorkspaceContext(
                name, draftOverride, Permission.PROJECT_EDIT
        );
        StatisticalProfile.PrivacySettings privacy = normalizeForServerProfiling(
                (privacyJson != null && !privacyJson.isBlank())
                        ? jsonMapper.readValue(privacyJson, StatisticalProfile.PrivacySettings.class)
                        : StatisticalProfile.PrivacySettings.defaults()
        );
        ProfileApplier.ApplyOptions options = (optionsJson != null && !optionsJson.isBlank())
                ? jsonMapper.readValue(optionsJson, ProfileApplier.ApplyOptions.class)
                : ProfileApplier.ApplyOptions.defaults();

        Map<String, InputStream> streams = new LinkedHashMap<>();
        try {
            boolean singleOverride = files.size() == 1 && table != null && !table.isBlank();
            for (MultipartFile file : files) {
                if (file == null || file.isEmpty()) continue;
                String key = singleOverride
                        ? table.trim()
                        : CsvProfileExtractor.stripCsvExtension(file.getOriginalFilename());
                streams.put(key, file.getInputStream());
            }
            if (streams.isEmpty()) {
                throw new IllegalArgumentException("Uploaded CSV file(s) are empty");
            }
            StatisticalProfile profile = new CsvProfileExtractor().profileStreams(streams, ctx.schema(), privacy);
            ProfileApplier.ApplyProfileResult applied = ProfileApplier.apply(
                    ctx.effectiveConfig(), ctx.schema(), profile, options
            );
            return new ProfileResponse(profile, applied, false);
        } finally {
            for (InputStream in : streams.values()) {
                try {
                    in.close();
                } catch (IOException e) {
                    log.debug("Failed to close uploaded CSV stream: {}", e.getMessage());
                }
            }
        }
    }

    @PostMapping("/profile/import")
    public ProfileResponse importProfile(
            @PathVariable String name,
            @RequestBody ImportProfileRequest req
    ) throws IOException {
        if (req == null || req.profile() == null) {
            throw new IllegalArgumentException("A valid zero-PII profile.json payload is required");
        }
        StatisticalProfile clamped = StatisticalProfile.clampUntrustedImport(req.profile());
        WorkspaceService.WorkspaceContext ctx = workspaceService.loadWorkspaceContext(
                name, req.configOverride(), Permission.PROJECT_EDIT
        );
        ProfileApplier.ApplyProfileResult applied = ProfileApplier.apply(
                ctx.effectiveConfig(), ctx.schema(), clamped, req.options()
        );
        return new ProfileResponse(clamped, applied, false);
    }

    @PostMapping("/pii/scan")
    public PiiScanResponse scanPii(@PathVariable String name) throws IOException {
        WorkspaceService.WorkspaceContext ctx = workspaceService.loadWorkspaceContext(
                name, null, Permission.PROJECT_READ
        );
        return new PiiScanResponse(PiiClassifier.classifySchema(ctx.schema()));
    }

    @PostMapping("/pii/apply")
    public AutoPiiResponse applyPii(
            @PathVariable String name,
            @RequestBody ApplyPiiRequest req
    ) throws IOException {
        if (req == null) {
            throw new IllegalArgumentException("Request body is required");
        }
        WorkspaceService.WorkspaceContext ctx = workspaceService.loadWorkspaceContext(
                name, req.config(), Permission.PROJECT_EDIT
        );
        boolean applyGen = req.applyGenerationRules() == null || req.applyGenerationRules();
        boolean applyMask = Boolean.TRUE.equals(req.applyMaskingPolicy());
        boolean overwrite = Boolean.TRUE.equals(req.overwriteExisting());

        PiiClassifier.AutoPiiResult res = PiiClassifier.applyAutoPiiRules(
                ctx.effectiveConfig(), ctx.schema(), req.findings(), applyGen, applyMask, overwrite
        );
        List<ValidationIssue> issues = workspaceService.validateDetailed(ctx.schema(), res.config());
        return new AutoPiiResponse(
                res.config(), res.generationRulesAdded(), res.maskingRulesAdded(), res.details(), issues
        );
    }

    @PostMapping("/schema/drift-impact")
    public List<SchemaDriftAnalyzer.ImpactedRule> driftImpact(
            @PathVariable String name,
            @RequestBody DriftImpactRequest req
    ) throws IOException {
        if (req == null || req.diff() == null) return List.of();
        WorkspaceService.WorkspaceContext ctx = workspaceService.loadWorkspaceContext(
                name, req.config(), Permission.PROJECT_READ
        );
        return SchemaDriftAnalyzer.analyzeImpact(ctx.schema(), req.diff(), ctx.effectiveConfig());
    }

    @PostMapping("/schema/drift-heal")
    public SchemaDriftAnalyzer.HealResult driftHeal(
            @PathVariable String name,
            @RequestBody(required = false) DriftHealRequest req
    ) throws IOException {
        ProjectConfig draft = req != null ? req.config() : null;
        WorkspaceService.WorkspaceContext ctx = workspaceService.loadWorkspaceContext(
                name, draft, Permission.PROJECT_EDIT
        );
        return SchemaDriftAnalyzer.autoHeal(ctx.schema(), ctx.effectiveConfig());
    }

    private static StatisticalProfile.PrivacySettings normalizeForServerProfiling(
            StatisticalProfile.PrivacySettings p
    ) {
        if (p == null) {
            return StatisticalProfile.PrivacySettings.defaults();
        }
        Double eps = p.epsilon();
        if (p.differentialPrivacyEnabled() && eps == null) {
            eps = Double.valueOf(2.0);
        }
        int k = p.kAnonymityThreshold() <= 0 ? 5 : p.kAnonymityThreshold();
        if (Objects.equals(eps, p.epsilon()) && k == p.kAnonymityThreshold()) {
            return p;
        }
        return new StatisticalProfile.PrivacySettings(
                p.differentialPrivacyEnabled(), eps, k,
                p.maxEnumCardinality(), p.maxSampleRowsPerTable(), p.suppressPiiHistograms(), p.seed()
        );
    }
}
