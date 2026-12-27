package dev.sdg.server.api;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.view.ViewSynthesisModels;
import dev.sdg.exporters.WarehouseDdlGenerator;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.Map;

/**
 * Validated request and response DTOs for SDG Studio's v0.3.0 capabilities:
 * live in-memory preview, SQL view-driven synthesis, live DB view introspection,
 * and guarded target-schema DDL provisioning.
 */
public final class StudioFeaturesDtos {

    private StudioFeaturesDtos() {}

    /** Request body for {@code POST /api/v1/projects/{project}/preview/live}. */
    public record PreviewRequest(
            ProjectConfig draftConfig,
            @Size(max = 256, message = "must be at most 256 characters")
            String focusTable,
            Long seed,
            @Min(value = 1, message = "must be >= 1")
            @Max(value = 50, message = "must be <= 50")
            Integer rows,
            @Size(max = 500, message = "must contain at most 500 tables")
            List<String> subsetTables,
            Boolean includeChildTables
    ) {
        public PreviewRequest(ProjectConfig draftConfig, String focusTable, Long seed, Integer rows) {
            this(draftConfig, focusTable, seed, rows, null, null);
        }
    }

    /** Request body for {@code POST /api/v1/projects/{project}/views/analyze}. */
    public record ViewAnalyzeRequest(
            @NotBlank(message = "must not be blank")
            @Size(max = 65_536, message = "must be at most 65536 characters")
            String viewSql,
            ProjectConfig draftConfig,
            String applyMode,
            @Size(max = 128, message = "must be at most 128 characters")
            String scenarioName,
            @Min(value = 1, message = "must be >= 1")
            @Max(value = 10_000, message = "must be <= 10000")
            Integer scenarioCount,
            @Min(value = 1, message = "must be >= 1")
            @Max(value = 200, message = "must be <= 200")
            Integer previewRows,
            Long seed
    ) {}

    /** Response payload for {@code POST /api/v1/projects/{project}/views/analyze}. */
    public record ViewAnalyzeResponse(
            String viewName,
            String applyMode,
            List<String> baseTables,
            List<String> requiredParentTables,
            List<String> unmappedTables,
            List<ViewSynthesisModels.ViewJoinEdge> joins,
            List<ViewSynthesisModels.ViewProjection> projections,
            List<ViewSynthesisModels.ViewPredicate> predicates,
            List<String> groupByColumns,
            List<String> warnings,
            List<String> validationIssues,
            List<String> appliedRuleSummaries,
            ProjectConfig compiledConfig,
            List<String> previewColumns,
            List<Map<String, Object>> previewViewRows,
            int matchedRows,
            int evaluatedRows,
            Map<String, List<Map<String, Object>>> previewBaseTableRows
    ) {
        public static ViewAnalyzeResponse fromPlan(ViewSynthesisModels.ViewSynthesisPlan plan) {
            ViewSynthesisModels.ViewAnalysis analysis = plan.analysis();
            return new ViewAnalyzeResponse(
                    plan.viewName(),
                    plan.applyMode().name(),
                    plan.baseTables(),
                    plan.requiredParentTables(),
                    analysis != null ? analysis.unmappedTables() : List.of(),
                    analysis != null ? analysis.joins() : List.of(),
                    analysis != null ? analysis.projections() : List.of(),
                    analysis != null ? analysis.predicates() : List.of(),
                    analysis != null ? analysis.groupByColumns() : List.of(),
                    analysis != null ? analysis.warnings() : List.of(),
                    plan.validationIssues(),
                    plan.appliedRuleSummaries(),
                    plan.compiledConfig(),
                    plan.previewColumns(),
                    plan.previewViewRows(),
                    plan.matchedRows(),
                    plan.evaluatedRows(),
                    plan.previewBaseTableRows()
            );
        }
    }

    /** Request body for {@code POST /api/v1/projects/{project}/views/introspect-live}. */
    public record LiveViewsIntrospectRequest(
            @NotBlank(message = "must not be blank")
            @Size(max = 2048, message = "must be at most 2048 characters")
            String jdbcUrl,
            String username,
            String password,
            String passwordRef,
            @Size(max = 128, message = "must be at most 128 characters")
            String schemaFilter,
            String dialect
    ) {}

    /** Single database view descriptor returned by live DB view introspection. */
    public record LiveViewInfo(
            String schema,
            String name,
            String qualifiedName,
            String definitionSql
    ) {}

    /** Response payload for {@code POST /api/v1/projects/{project}/views/introspect-live}. */
    public record LiveViewsIntrospectResponse(
            List<LiveViewInfo> views,
            List<String> warnings
    ) {}

    /** Request body for {@code POST /api/v1/projects/{project}/target-schema/plan}. */
    public record TargetSchemaPlanRequest(
            @NotBlank(message = "must not be blank")
            @Size(max = 2048, message = "must be at most 2048 characters")
            String jdbcUrl,
            String username,
            String password,
            String passwordRef,
            String dialect,
            String dataSourceId,
            List<String> subsetTables,
            Boolean includeChildTables,
            String mode,
            Boolean deferForeignKeys,
            Boolean includeCheckConstraints,
            Boolean allowProtectedHost
    ) {}

    /** Request body for {@code POST /api/v1/projects/{project}/target-schema/apply}. */
    public record TargetSchemaApplyRequest(
            @NotBlank(message = "must not be blank")
            @Size(max = 2048, message = "must be at most 2048 characters")
            String jdbcUrl,
            String username,
            String password,
            String passwordRef,
            String dialect,
            String dataSourceId,
            List<String> subsetTables,
            Boolean includeChildTables,
            String mode,
            Boolean deferForeignKeys,
            Boolean includeCheckConstraints,
            Boolean allowProtectedHost,
            Boolean confirmDestructiveRecreate,
            String confirmTargetToken,
            Boolean applyForeignKeysNow
    ) {}

    /** Request body for {@code POST /api/v1/projects/{project}/preview/micro}. */
    public record MicroPreviewRequest(
            @NotBlank(message = "must not be blank")
            @Size(max = 256, message = "must be at most 256 characters")
            String focusTable,
            dev.sdg.core.config.TableConfig tableConfigOverride,
            Boolean includeSavedBaseline,
            ProjectConfig draftConfig,
            Long seed,
            @Min(value = 1, message = "must be >= 1")
            @Max(value = 25, message = "must be <= 25")
            Integer rows
    ) {}

    /** Request body for {@code POST /api/v1/projects/{project}/runs/plan-shards}. */
    public record PlanShardsRequest(
            dev.sdg.core.config.ShardConfig.ShardMode mode,
            @Min(value = 1, message = "must be >= 1")
            @Max(value = 256, message = "must be <= 256")
            Integer shardCount,
            @Size(max = 256, message = "must be at most 256 characters")
            String rootTable,
            dev.sdg.core.config.ShardConfig.ShardPhase phase,
            String referenceDate,
            ProjectConfig draftConfig
    ) {}

    /** Single shard allocation entry in {@link ShardPlanResponse}. */
    public record ShardAllocation(
            int shardIndex,
            int tableCount,
            long estimatedRows,
            double weightPct,
            List<String> assignedTables
    ) {}

    /** Response payload for {@code POST /api/v1/projects/{project}/runs/plan-shards}. */
    public record ShardPlanResponse(
            String mode,
            int shardCount,
            String phase,
            String rootTable,
            long totalEstimatedRows,
            double skewRatio,
            List<ShardAllocation> shards,
            String helmValuesYaml,
            List<String> warnings
    ) {}

    /** Request body for {@code POST /api/v1/projects/{project}/rules/compile}. */
    public record CompileRuleRequest(
            @NotBlank(message = "must not be blank")
            @Size(max = 2000, message = "must be at most 2000 characters")
            String prompt,
            @Size(max = 256, message = "must be at most 256 characters")
            String tableHint,
            ProjectConfig draftConfig
    ) {}

    /** Response payload for {@code POST /api/v1/projects/{project}/rules/compile}. */
    public record CompileRuleResponse(
            boolean matched,
            String summary,
            String ruleKind,
            String targetTable,
            List<String> targetColumns,
            ProjectConfig candidateConfig,
            String candidateYaml,
            String patchYaml,
            List<dev.sdg.core.config.ValidationIssue> issues,
            double confidence,
            List<String> warnings
    ) {}

    /** Request body for {@code POST /api/v1/projects/{project}/warehouse-ddl}. */
    public record WarehouseDdlRequest(
            @NotNull(message = "target warehouse is required")
            WarehouseDdlGenerator.WarehouseTarget target,
            @Size(max = 128, message = "must be at most 128 characters")
            String catalog,
            @Size(max = 128, message = "must be at most 128 characters")
            String schema,
            @Size(max = 256, message = "must be at most 256 characters")
            String stage,
            @Size(max = 512, message = "must be at most 512 characters")
            String uriPrefix,
            @Size(max = 256, message = "must be at most 256 characters")
            String iamRole,
            Boolean copyIntoForDatabricks,
            String dataSourceId,
            @Size(max = 500, message = "must contain at most 500 tables")
            List<String> subsetTables,
            Boolean includeChildTables
    ) {}

    /** Response payload for {@code POST /api/v1/projects/{project}/warehouse-ddl}. */
    public record WarehouseDdlResponse(
            WarehouseDdlGenerator.WarehouseTarget target,
            String fileName,
            String sqlScript,
            Map<String, String> statementsByTable,
            int tableCount
    ) {}
}
