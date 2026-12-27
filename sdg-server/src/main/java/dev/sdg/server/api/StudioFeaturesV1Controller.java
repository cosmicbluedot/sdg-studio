package dev.sdg.server.api;

import dev.sdg.core.generator.InMemoryPreviewRunner;
import dev.sdg.exporters.TargetSchemaProvisioner;
import dev.sdg.server.api.StudioFeaturesDtos.*;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.sql.SQLException;

/**
 * Canonical {@code /api/v1/projects/{project}/**} REST controller for SDG Studio v0.3.0
 * features: bounded live 25-row in-memory preview, SQL view-driven synthesis &amp; live view
 * introspection, and guarded target-schema DDL provisioning.
 */
@RestController
@RequestMapping("/api/v1/projects/{project}")
public class StudioFeaturesV1Controller {

    private final StudioFeaturesService service;

    public StudioFeaturesV1Controller(StudioFeaturesService service) {
        this.service = service;
    }

    @PostMapping("/preview/live")
    public InMemoryPreviewRunner.PreviewResult previewLive(
            @PathVariable String project,
            @Valid @RequestBody(required = false) PreviewRequest request
    ) throws IOException {
        return service.preview(project, request);
    }

    @PostMapping("/preview/micro")
    public InMemoryPreviewRunner.MicroPreviewResult previewMicro(
            @PathVariable String project,
            @Valid @RequestBody MicroPreviewRequest request
    ) throws IOException {
        return service.microPreview(project, request);
    }

    @PostMapping("/runs/plan-shards")
    public ShardPlanResponse planShards(
            @PathVariable String project,
            @Valid @RequestBody(required = false) PlanShardsRequest request
    ) throws IOException {
        return service.planShards(project, request);
    }

    @PostMapping("/rules/compile")
    public CompileRuleResponse compileRule(
            @PathVariable String project,
            @Valid @RequestBody CompileRuleRequest request
    ) throws IOException {
        return service.compileRule(project, request);
    }

    @PostMapping("/views/analyze")
    public ViewAnalyzeResponse analyzeView(
            @PathVariable String project,
            @Valid @RequestBody ViewAnalyzeRequest request
    ) throws IOException {
        return service.analyzeView(project, request);
    }

    @PostMapping("/views/introspect-live")
    public LiveViewsIntrospectResponse introspectLiveViews(
            @PathVariable String project,
            @Valid @RequestBody LiveViewsIntrospectRequest request
    ) throws SQLException {
        return service.introspectLiveViews(project, request);
    }

    @PostMapping("/target-schema/plan")
    public TargetSchemaProvisioner.ProvisionPlan planTargetSchema(
            @PathVariable String project,
            @Valid @RequestBody TargetSchemaPlanRequest request
    ) throws IOException, SQLException {
        return service.planTargetSchema(project, request);
    }

    @PostMapping("/target-schema/apply")
    public TargetSchemaProvisioner.ProvisionResult applyTargetSchema(
            @PathVariable String project,
            @Valid @RequestBody TargetSchemaApplyRequest request
    ) throws IOException, SQLException {
        return service.applyTargetSchema(project, request);
    }

    @PostMapping("/warehouse-ddl")
    public WarehouseDdlResponse generateWarehouseDdl(
            @PathVariable String project,
            @Valid @RequestBody WarehouseDdlRequest request
    ) throws IOException {
        return service.generateWarehouseDdl(project, request);
    }
}
