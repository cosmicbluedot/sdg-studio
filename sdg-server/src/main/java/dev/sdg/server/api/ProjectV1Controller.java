package dev.sdg.server.api;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.exporters.JdbcRunRollback;
import dev.sdg.server.ApiDtos;
import dev.sdg.server.CursorPage;
import dev.sdg.server.GenerationJobService;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.WorkspaceService;
import dev.sdg.server.api.ApiV1Dtos.*;
import dev.sdg.server.storage.ArtifactStore;
import dev.sdg.server.storage.ProjectRevision;
import dev.sdg.server.vending.VendingModels.*;
import dev.sdg.server.vending.VendingService;
import dev.sdg.server.webhooks.WebhookModels.WebhookDeliveryView;
import dev.sdg.server.webhooks.WebhookModels.WebhookTestResult;
import dev.sdg.server.webhooks.WebhookModels.WebhookView;
import dev.sdg.server.webhooks.WebhookService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.NoSuchElementException;

/**
 * Canonical, versioned REST API v1 for SDG Studio using consistent "project" noun naming,
 * semantic HTTP status codes ({@code 201 Created}, {@code 202 Accepted}, {@code 204 No Content}),
 * {@code Location}/{@code Retry-After}/{@code ETag} headers, cursor pagination, and Jakarta Validation.
 */
@RestController
@RequestMapping("/api/v1")
public class ProjectV1Controller {

    private final WorkspaceService workspaceService;
    private final GenerationJobService jobService;
    private final VendingService vendingService;
    private final WebhookService webhookService;
    private final dev.sdg.server.compliance.ComplianceAttestationService attestationService;
    private final SdgProperties props;

    public ProjectV1Controller(
            WorkspaceService workspaceService,
            GenerationJobService jobService,
            VendingService vendingService,
            WebhookService webhookService,
            dev.sdg.server.compliance.ComplianceAttestationService attestationService,
            SdgProperties props
    ) {
        this.workspaceService = workspaceService;
        this.jobService = jobService;
        this.vendingService = vendingService;
        this.webhookService = webhookService;
        this.attestationService = attestationService;
        this.props = props;
    }

    // -------------------------------------------------------------------------
    // Projects
    // -------------------------------------------------------------------------

    @GetMapping("/projects")
    public CursorPage<ApiDtos.WorkspaceSummary> listProjects(
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit
    ) throws IOException {
        return CursorPage.slice(workspaceService.listWorkspaces(), cursor, limit);
    }

    @PostMapping("/projects")
    public ResponseEntity<ApiDtos.WorkspaceSummary> createProject(@Valid @RequestBody CreateProjectRequest req) throws IOException {
        ApiDtos.WorkspaceSummary created = workspaceService.createWorkspace(
                new ApiDtos.CreateWorkspaceRequest(req.name(), req.dialect(), req.seed(), req.defaultRows()));
        return ResponseEntity.created(URI.create("/api/v1/projects/" + enc(created.name()))).body(created);
    }

    @GetMapping("/projects/{project}")
    public ApiDtos.WorkspaceSummary getProject(@PathVariable String project) throws IOException {
        String safe = WorkspaceService.sanitizeWorkspaceName(project);
        return workspaceService.listWorkspaces().stream()
                .filter(w -> w.name().equalsIgnoreCase(safe))
                .findFirst()
                .orElseThrow(() -> new NoSuchElementException("Project not found: " + project));
    }

    @PatchMapping("/projects/{project}")
    public ApiDtos.WorkspaceSummary renameProject(
            @PathVariable String project,
            @Valid @RequestBody RenameProjectRequest req
    ) throws IOException {
        return workspaceService.renameWorkspace(project, req.name());
    }

    @DeleteMapping("/projects/{project}")
    public ResponseEntity<Void> deleteProject(@PathVariable String project) throws IOException {
        if (!props.isProjectDeleteAllowed()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Project deletion is disabled (restricted to administrators).");
        }
        workspaceService.deleteWorkspace(project);
        jobService.removeRunsForWorkspace(project);
        vendingService.deleteForWorkspace(project);
        webhookService.deleteForProject(project);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/projects/{project}/clone")
    public ResponseEntity<ApiDtos.WorkspaceSummary> cloneProject(
            @PathVariable String project,
            @Valid @RequestBody CloneProjectRequest req
    ) throws IOException {
        ApiDtos.WorkspaceSummary cloned = workspaceService.cloneWorkspace(project, req.targetName());
        return ResponseEntity.created(URI.create("/api/v1/projects/" + enc(cloned.name()))).body(cloned);
    }

    @GetMapping("/projects/{project}/config")
    public ResponseEntity<ProjectConfig> getConfig(@PathVariable String project) throws IOException {
        ProjectConfig cfg = workspaceService.getConfig(project);
        int version = workspaceService.getVersion(project);
        return ResponseEntity.ok()
                .eTag("\"v" + version + "\"")
                .header("X-SDG-Version", String.valueOf(version))
                .body(cfg);
    }

    @PutMapping("/projects/{project}/config")
    public ResponseEntity<ProjectConfig> saveConfig(
            @PathVariable String project,
            @RequestBody ProjectConfig config,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch,
            @RequestParam(required = false) Integer expectedVersion,
            @RequestParam(required = false) String summary
    ) throws IOException {
        Integer effectiveExpected = expectedVersion != null ? expectedVersion : parseVersionHeader(ifMatch);
        ProjectConfig saved = workspaceService.saveConfig(project, config, effectiveExpected, summary);
        int version = workspaceService.getVersion(project);
        return ResponseEntity.ok()
                .eTag("\"v" + version + "\"")
                .header("X-SDG-Version", String.valueOf(version))
                .body(saved);
    }

    @GetMapping("/projects/{project}/schema")
    public ApiDtos.SchemaResponse getSchema(@PathVariable String project) throws IOException {
        return workspaceService.getSchemaAndPlan(project);
    }

    @GetMapping("/projects/{project}/revisions")
    public CursorPage<ProjectRevision> listRevisions(
            @PathVariable String project,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit
    ) {
        return CursorPage.slice(workspaceService.listRevisions(project), cursor, limit);
    }

    @GetMapping("/projects/{project}/revisions/{revNo}")
    public ProjectRevision getRevision(@PathVariable String project, @PathVariable int revNo) {
        return workspaceService.getRevision(project, revNo)
                .orElseThrow(() -> new NoSuchElementException("Revision v" + revNo + " not found"));
    }

    @PostMapping("/projects/{project}/revisions/{revNo}/restore")
    public ResponseEntity<ProjectConfig> restoreRevision(
            @PathVariable String project,
            @PathVariable int revNo
    ) throws IOException {
        ProjectConfig restored = workspaceService.restoreRevision(project, revNo);
        int version = workspaceService.getVersion(project);
        return ResponseEntity.ok()
                .eTag("\"v" + version + "\"")
                .header("X-SDG-Version", String.valueOf(version))
                .body(restored);
    }

    // -------------------------------------------------------------------------
    // Runs & Copy-Mask
    // -------------------------------------------------------------------------

    @PostMapping("/projects/{project}/runs")
    public ResponseEntity<ApiDtos.RunStatusResponse> startRun(
            @PathVariable String project,
            @RequestBody(required = false) ApiDtos.GenerateRequest req,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey
    ) throws IOException {
        ApiDtos.RunStatusResponse run = jobService.startGeneration(project, req, idempotencyKey);
        return ResponseEntity.accepted()
                .location(URI.create("/api/v1/runs/" + enc(run.runId())))
                .header(HttpHeaders.RETRY_AFTER, "2")
                .body(run);
    }

    @GetMapping("/projects/{project}/runs")
    public CursorPage<ApiDtos.RunStatusResponse> listProjectRuns(
            @PathVariable String project,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit
    ) {
        return CursorPage.slice(jobService.listRuns(project), cursor, limit);
    }

    @PostMapping("/projects/{project}/copy-mask")
    public ResponseEntity<ApiDtos.RunStatusResponse> startCopyMask(
            @PathVariable String project,
            @RequestBody ApiDtos.CopyMaskRequest req,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey
    ) throws Exception {
        ApiDtos.RunStatusResponse run = jobService.startCopyAndMaskAsync(project, req, idempotencyKey);
        return ResponseEntity.accepted()
                .location(URI.create("/api/v1/runs/" + enc(run.runId())))
                .header(HttpHeaders.RETRY_AFTER, "2")
                .body(run);
    }

    @PostMapping("/projects/{project}/copy-mask/policy-report")
    public ApiDtos.PiiPolicyReportResponse evaluateCopyMaskPolicyReport(
            @PathVariable String project,
            @RequestBody(required = false) ApiDtos.CopyMaskPolicyReportRequest req
    ) throws IOException {
        return jobService.evaluateCopyMaskPolicyReport(project, req);
    }

    @GetMapping("/runs")
    public CursorPage<ApiDtos.RunStatusResponse> listRuns(
            @RequestParam(required = false) String project,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit
    ) {
        return CursorPage.slice(jobService.listRuns(project), cursor, limit);
    }

    @GetMapping("/runs/{runId}")
    public ApiDtos.RunStatusResponse getRun(@PathVariable String runId) {
        return jobService.getRun(runId);
    }

    @PostMapping("/runs/{runId}/cancel")
    public ApiDtos.RunStatusResponse cancelRun(@PathVariable String runId) {
        return jobService.cancelRun(runId);
    }

    @PostMapping("/runs/{runId}/rollback")
    public JdbcRunRollback.RollbackResult rollbackRun(
            @PathVariable String runId,
            @RequestBody ApiDtos.RollbackRequest req
    ) throws Exception {
        return jobService.rollbackRun(runId, req);
    }

    @GetMapping(value = "/runs/{runId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamRunEvents(
            @PathVariable String runId,
            @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId
    ) {
        return jobService.subscribe(runId, lastEventId);
    }

    @GetMapping("/runs/{runId}/download-zip")
    public void downloadRunZip(@PathVariable String runId, HttpServletResponse response) throws IOException {
        ApiDtos.RunStatusResponse run = jobService.getRun(runId);
        response.setContentType("application/zip");
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION,
                "attachment; filename=\"" + run.workspace() + "-" + runId + ".zip\"");
        jobService.streamRunZip(runId, response.getOutputStream());
    }

    private static final int MAX_PREVIEW_BYTES = 1_048_576;

    @GetMapping("/runs/{runId}/files/**")
    public ResponseEntity<Resource> downloadArtifact(
            @PathVariable String runId,
            @RequestParam(required = false) Integer maxBytes,
            HttpServletRequest request
    ) throws IOException {
        String prefix = "/api/v1/runs/" + runId + "/files/";
        String relPath = request.getRequestURI().substring(request.getRequestURI().indexOf(prefix) + prefix.length());
        ArtifactStore.ArtifactStream artifact = jobService.openArtifact(runId, relPath);
        MediaType mediaType = resolveArtifactMediaType(artifact.filename());

        if (maxBytes != null) {
            int limit = Math.max(1, Math.min(maxBytes, MAX_PREVIEW_BYTES));
            byte[] raw;
            try (InputStream in = artifact.inputStream()) {
                raw = in.readNBytes(limit + 1);
            }
            boolean truncated = raw.length > limit;
            int previewLen = truncated ? trimIncompleteUtf8Tail(raw, limit) : raw.length;
            ResponseEntity.BodyBuilder builder = ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"" + artifact.filename() + "\"")
                    .header("X-SDG-Truncated", String.valueOf(truncated))
                    .cacheControl(CacheControl.noStore())
                    .contentType(mediaType)
                    .contentLength(previewLen);
            if (artifact.contentLength() >= 0) {
                builder.header("X-SDG-Total-Bytes", String.valueOf(artifact.contentLength()));
            }
            return builder.body(new ByteArrayResource(Arrays.copyOf(raw, previewLen)));
        }

        ResponseEntity.BodyBuilder builder = ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + artifact.filename() + "\"")
                .contentType(mediaType);
        if (artifact.contentLength() >= 0) {
            builder.contentLength(artifact.contentLength());
        }
        return builder.body(new InputStreamResource(artifact.inputStream()));
    }

    private static MediaType resolveArtifactMediaType(String filename) {
        String lower = filename == null ? "" : filename.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".sql") || lower.endsWith(".txt") || lower.endsWith(".log")
                || lower.endsWith(".sh") || lower.endsWith(".ctl") || lower.endsWith(".bat")) {
            return MediaType.parseMediaType("text/plain;charset=UTF-8");
        }
        if (lower.endsWith(".csv")) return MediaType.parseMediaType("text/csv;charset=UTF-8");
        if (lower.endsWith(".json")) return MediaType.APPLICATION_JSON;
        if (lower.endsWith(".ndjson") || lower.endsWith(".jsonl")) {
            return MediaType.parseMediaType("application/x-ndjson;charset=UTF-8");
        }
        if (lower.endsWith(".md")) return MediaType.parseMediaType("text/markdown;charset=UTF-8");
        if (lower.endsWith(".yaml") || lower.endsWith(".yml")) {
            return MediaType.parseMediaType("application/yaml;charset=UTF-8");
        }
        return MediaType.APPLICATION_OCTET_STREAM;
    }

    private static int trimIncompleteUtf8Tail(byte[] buf, int len) {
        int i = len - 1;
        int cont = 0;
        while (i >= 0 && (buf[i] & 0xC0) == 0x80 && cont < 3) {
            i--;
            cont++;
        }
        if (i < 0) return len;
        int lead = buf[i] & 0xFF;
        int expectedLen = lead < 0x80 ? 1 : (lead & 0xE0) == 0xC0 ? 2 : (lead & 0xF0) == 0xE0 ? 3 : 4;
        return (len - i) < expectedLen ? i : len;
    }

    @GetMapping("/runs/{runId}/attestation")
    public ResponseEntity<?> runAttestation(
            @PathVariable String runId,
            @RequestParam(defaultValue = "json") String format
    ) {
        java.util.Map<String, Object> cert = attestationService.buildRunAttestation(runId);
        return formatAttestation(cert, format, "attestation-" + runId);
    }

    @PostMapping("/projects/{project}/profile/attestation")
    public ResponseEntity<?> profileAttestation(
            @PathVariable String project,
            @RequestBody dev.sdg.core.profiler.StatisticalProfile profile,
            @RequestParam(defaultValue = "json") String format
    ) throws Exception {
        java.util.Map<String, Object> cert = attestationService.buildProfileAttestation(project, profile);
        return formatAttestation(cert, format, "profile-attestation-" + WorkspaceService.sanitizeWorkspaceName(project));
    }

    private ResponseEntity<?> formatAttestation(java.util.Map<String, Object> cert, String format, String baseName) {
        String fmt = format != null ? format.trim().toLowerCase(java.util.Locale.ROOT) : "json";
        return switch (fmt) {
            case "html" -> ResponseEntity.ok()
                    .contentType(MediaType.TEXT_HTML)
                    .body(attestationService.toHtml(cert));
            case "md", "markdown" -> ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType("text/markdown;charset=UTF-8"))
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + baseName + ".md\"")
                    .body(attestationService.toMarkdown(cert));
            default -> ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(cert);
        };
    }

    // -------------------------------------------------------------------------
    // Vending & Leased Pools
    // -------------------------------------------------------------------------

    @PostMapping("/projects/{project}/vend")
    public VendResponse vend(
            @PathVariable String project,
            @RequestBody(required = false) VendRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey
    ) throws IOException {
        return vendingService.vendStateless(project, request, idempotencyKey);
    }

    @GetMapping("/projects/{project}/scenarios")
    public List<ScenarioSummary> listScenarios(@PathVariable String project) {
        return vendingService.listScenarios(project);
    }

    @PostMapping("/projects/{project}/scenarios")
    public ResponseEntity<ScenarioSummary> createScenario(
            @PathVariable String project,
            @Valid @RequestBody CreateScenarioRequest request
    ) throws IOException {
        ScenarioSummary created = vendingService.createScenario(project, request.toSaveRequest());
        return ResponseEntity.created(URI.create("/api/v1/projects/" + enc(project)
                + "/scenarios/" + enc(created.scenario().slug()))).body(created);
    }

    @PutMapping("/projects/{project}/scenarios/{slug}")
    public ScenarioSummary updateScenario(
            @PathVariable String project,
            @PathVariable String slug,
            @RequestBody SaveScenarioRequest request
    ) {
        return vendingService.updateScenario(project, slug, request);
    }

    @DeleteMapping("/projects/{project}/scenarios/{slug}")
    public ResponseEntity<Void> deleteScenario(@PathVariable String project, @PathVariable String slug) {
        vendingService.deleteScenario(project, slug);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/projects/{project}/scenarios/{slug}/refill")
    public RefillResponse refillScenario(
            @PathVariable String project,
            @PathVariable String slug,
            @RequestBody(required = false) RefillRequest request
    ) throws IOException {
        return vendingService.refillPool(project, slug, request != null ? request.count() : null);
    }

    @PostMapping("/projects/{project}/scenarios/{slug}/checkout")
    public CheckoutResponse checkoutScenario(
            @PathVariable String project,
            @PathVariable String slug,
            @RequestBody(required = false) CheckoutRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey
    ) throws Exception {
        return vendingService.checkout(project, slug, request, idempotencyKey);
    }

    @GetMapping("/projects/{project}/leases")
    public CursorPage<LeaseView> listLeases(
            @PathVariable String project,
            @RequestParam(required = false) String scenario,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit
    ) {
        return CursorPage.slice(vendingService.listLeases(project, scenario, CursorPage.MAX_LIMIT), cursor, limit);
    }

    @PostMapping("/projects/{project}/leases/{leaseId}/renew")
    public LeaseView renewLease(
            @PathVariable String project,
            @PathVariable String leaseId,
            @RequestBody(required = false) RenewRequest request
    ) {
        return vendingService.renewLease(project, leaseId, request != null ? request.ttlSeconds() : null);
    }

    @PostMapping("/projects/{project}/leases/{leaseId}/release")
    public ReleaseResponse releaseLease(
            @PathVariable String project,
            @PathVariable String leaseId,
            @RequestBody(required = false) ReleaseRequest request
    ) throws Exception {
        return vendingService.releaseLease(project, leaseId, request);
    }

    // -------------------------------------------------------------------------
    // Webhooks
    // -------------------------------------------------------------------------

    @GetMapping("/projects/{project}/webhooks")
    public List<WebhookView> listWebhooks(@PathVariable String project) {
        return webhookService.list(project);
    }

    @PostMapping("/projects/{project}/webhooks")
    public ResponseEntity<WebhookView> createWebhook(
            @PathVariable String project,
            @Valid @RequestBody CreateWebhookRequest request
    ) {
        WebhookView created = webhookService.create(
                project, request.targetUrl(), request.events(), request.signingSecret(), request.enabled());
        return ResponseEntity.created(URI.create("/api/v1/projects/" + enc(project)
                + "/webhooks/" + enc(created.webhookId()))).body(created);
    }

    @DeleteMapping("/projects/{project}/webhooks/{webhookId}")
    public ResponseEntity<Void> deleteWebhook(
            @PathVariable String project,
            @PathVariable String webhookId
    ) {
        webhookService.delete(project, webhookId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/projects/{project}/webhooks/{webhookId}/test")
    public WebhookTestResult testWebhook(
            @PathVariable String project,
            @PathVariable String webhookId
    ) {
        return webhookService.sendTest(project, webhookId);
    }

    @GetMapping("/projects/{project}/webhooks/{webhookId}/deliveries")
    public List<WebhookDeliveryView> listWebhookDeliveries(
            @PathVariable String project,
            @PathVariable String webhookId,
            @RequestParam(defaultValue = "25") int limit
    ) {
        return webhookService.listDeliveries(project, webhookId, limit);
    }

    private static String enc(String segment) {
        return URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static Integer parseVersionHeader(String ifMatch) {
        if (ifMatch == null || ifMatch.isBlank()) return null;
        String cleaned = ifMatch.trim();
        if (cleaned.startsWith("W/")) cleaned = cleaned.substring(2).trim();
        cleaned = cleaned.replace("\"", "").trim();
        if (cleaned.startsWith("v") || cleaned.startsWith("V")) cleaned = cleaned.substring(1);
        if ("*".equals(cleaned)) return null;
        try {
            return Integer.parseInt(cleaned);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
