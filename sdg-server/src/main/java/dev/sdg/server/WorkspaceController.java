package dev.sdg.server;

import dev.sdg.core.config.GeneratorType;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.server.storage.AuditStore;
import dev.sdg.server.storage.ProjectRevision;
import dev.sdg.server.vending.VendingService;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class WorkspaceController {

    private final WorkspaceService workspaceService;
    private final GenerationJobService jobService;
    private final VendingService vendingService;
    private final dev.sdg.server.webhooks.WebhookService webhookService;
    private final SdgProperties props;

    public WorkspaceController(
            WorkspaceService workspaceService,
            GenerationJobService jobService,
            VendingService vendingService,
            dev.sdg.server.webhooks.WebhookService webhookService,
            SdgProperties props
    ) {
        this.workspaceService = workspaceService;
        this.jobService = jobService;
        this.vendingService = vendingService;
        this.webhookService = webhookService;
        this.props = props;
    }

    @GetMapping("/metadata")
    public Map<String, Object> metadata() {
        return Map.of(
                "dialects", DialectType.values(),
                "generatorTypes", GeneratorType.values(),
                "tableModes", TableMode.values(),
                "allowProjectDelete", props.isProjectDeleteAllowed(),
                "storageMode", workspaceService.storageMode(),
                "storageEngine", workspaceService.storageEngineLabel(),
                "authMode", props.auth().mode(),
                "correlatedGroupTypes", List.of("US_ADDRESS", "PERSON_EMAIL"),
                "fakerPresets", List.of(
                        "name.firstName", "name.lastName", "name.fullName",
                        "internet.emailAddress", "company.name", "address.city",
                        "address.stateAbbr", "address.zipCode", "phone.phoneNumber",
                        "lorem.sentence", "lorem.word", "finance.iban"
                )
        );
    }

    @GetMapping("/workspaces")
    public Object listWorkspaces(
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit
    ) throws IOException {
        List<ApiDtos.WorkspaceSummary> all = workspaceService.listWorkspaces();
        return (cursor != null || limit != null) ? CursorPage.slice(all, cursor, limit) : all;
    }

    @PostMapping("/workspaces")
    public ApiDtos.WorkspaceSummary createWorkspace(@RequestBody ApiDtos.CreateWorkspaceRequest req) throws IOException {
        return workspaceService.createWorkspace(req);
    }

    @DeleteMapping("/workspaces/{name}")
    public void deleteWorkspace(@PathVariable String name) throws IOException {
        if (!props.isProjectDeleteAllowed()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Project deletion is disabled (restricted to administrators).");
        }
        workspaceService.deleteWorkspace(name);
        jobService.removeRunsForWorkspace(name);
        vendingService.deleteForWorkspace(name);
        webhookService.deleteForProject(name);
    }

    @PostMapping("/workspaces/{name}/rename")
    public ApiDtos.WorkspaceSummary renameWorkspace(
            @PathVariable String name,
            @RequestBody Map<String, String> body
    ) throws IOException {
        String newName = body != null ? body.get("newName") : null;
        if (newName == null || newName.isBlank()) {
            throw new IllegalArgumentException("newName is required");
        }
        return workspaceService.renameWorkspace(name, newName);
    }

    @PostMapping("/workspaces/{name}/clone")
    public ApiDtos.WorkspaceSummary cloneWorkspace(
            @PathVariable String name,
            @RequestBody Map<String, String> body
    ) throws IOException {
        String targetName = body != null ? body.get("targetName") : null;
        if (targetName == null || targetName.isBlank()) {
            throw new IllegalArgumentException("targetName is required");
        }
        return workspaceService.cloneWorkspace(name, targetName);
    }

    @PostMapping("/workspaces/{name}/datasources")
    public ApiDtos.SchemaResponse addDataSource(
            @PathVariable String name,
            @RequestBody ApiDtos.AddDataSourceRequest req
    ) throws IOException {
        return workspaceService.addDataSource(name, req);
    }

    @DeleteMapping("/workspaces/{name}/datasources/{dsId}")
    public ApiDtos.SchemaResponse removeDataSource(
            @PathVariable String name,
            @PathVariable String dsId
    ) throws IOException {
        return workspaceService.removeDataSource(name, dsId);
    }

    @PostMapping("/workspaces/{name}/mappings")
    public ApiDtos.SchemaResponse addMapping(
            @PathVariable String name,
            @RequestBody ProjectConfig.LogicalForeignKeyConfig mapping
    ) throws IOException {
        return workspaceService.addMapping(name, mapping);
    }

    @DeleteMapping("/workspaces/{name}/mappings/{mappingName}")
    public ApiDtos.SchemaResponse removeMapping(
            @PathVariable String name,
            @PathVariable String mappingName
    ) throws IOException {
        return workspaceService.removeMapping(name, mappingName);
    }

    @GetMapping("/workspaces/{name}/config")
    public ResponseEntity<ProjectConfig> getConfig(@PathVariable String name) throws IOException {
        ProjectConfig cfg = workspaceService.getConfig(name);
        int version = workspaceService.getVersion(name);
        return ResponseEntity.ok()
                .eTag("\"v" + version + "\"")
                .header("X-SDG-Version", String.valueOf(version))
                .body(cfg);
    }

    @PutMapping("/workspaces/{name}/config")
    public ResponseEntity<ProjectConfig> saveConfig(
            @PathVariable String name,
            @RequestBody ProjectConfig config,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch,
            @RequestParam(required = false) Integer expectedVersion,
            @RequestParam(required = false) String summary
    ) throws IOException {
        Integer effectiveExpected = expectedVersion != null ? expectedVersion : parseVersionHeader(ifMatch);
        ProjectConfig saved = workspaceService.saveConfig(name, config, effectiveExpected, summary);
        int version = workspaceService.getVersion(name);
        return ResponseEntity.ok()
                .eTag("\"v" + version + "\"")
                .header("X-SDG-Version", String.valueOf(version))
                .body(saved);
    }

    @GetMapping(value = "/workspaces/{name}/config/yaml", produces = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<String> getConfigYaml(@PathVariable String name) throws IOException {
        String yaml = workspaceService.getConfigYaml(name);
        int version = workspaceService.getVersion(name);
        return ResponseEntity.ok()
                .eTag("\"v" + version + "\"")
                .header("X-SDG-Version", String.valueOf(version))
                .body(yaml);
    }

    @PutMapping(value = "/workspaces/{name}/config/yaml", consumes = MediaType.TEXT_PLAIN_VALUE)
    public ResponseEntity<ProjectConfig> saveConfigYaml(
            @PathVariable String name,
            @RequestBody String yaml,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch,
            @RequestParam(required = false) Integer expectedVersion,
            @RequestParam(required = false) String summary
    ) throws IOException {
        Integer effectiveExpected = expectedVersion != null ? expectedVersion : parseVersionHeader(ifMatch);
        ProjectConfig saved = workspaceService.saveConfigYaml(name, yaml, effectiveExpected, summary);
        int version = workspaceService.getVersion(name);
        return ResponseEntity.ok()
                .eTag("\"v" + version + "\"")
                .header("X-SDG-Version", String.valueOf(version))
                .body(saved);
    }

    @GetMapping("/workspaces/{name}/revisions")
    public Object listRevisions(
            @PathVariable String name,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit
    ) {
        List<ProjectRevision> all = workspaceService.listRevisions(name);
        return (cursor != null || limit != null) ? CursorPage.slice(all, cursor, limit) : all;
    }

    @GetMapping("/workspaces/{name}/revisions/{revNo}")
    public ProjectRevision getRevision(@PathVariable String name, @PathVariable int revNo) {
        return workspaceService.getRevision(name, revNo)
                .orElseThrow(() -> new java.util.NoSuchElementException("Revision v" + revNo + " not found"));
    }

    @PostMapping("/workspaces/{name}/revisions/{revNo}/restore")
    public ResponseEntity<ProjectConfig> restoreRevision(@PathVariable String name, @PathVariable int revNo) throws IOException {
        ProjectConfig restored = workspaceService.restoreRevision(name, revNo);
        int version = workspaceService.getVersion(name);
        return ResponseEntity.ok()
                .eTag("\"v" + version + "\"")
                .header("X-SDG-Version", String.valueOf(version))
                .body(restored);
    }

    @GetMapping("/workspaces/{name}/audit")
    public List<AuditStore.AuditEvent> listWorkspaceAudit(
            @PathVariable String name,
            @RequestParam(defaultValue = "50") int limit
    ) {
        return workspaceService.listAuditEvents(name, limit);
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

    @GetMapping("/workspaces/{name}/schema")
    public ApiDtos.SchemaResponse getSchema(@PathVariable String name) throws IOException {
        return workspaceService.getSchemaAndPlan(name);
    }

    @PostMapping("/workspaces/{name}/schema/reload-ddls")
    public ApiDtos.SchemaResponse reloadFromDdls(@PathVariable String name) throws IOException {
        return workspaceService.reloadFromDdls(name);
    }

    @PostMapping(value = "/workspaces/{name}/ddls", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiDtos.SchemaResponse uploadDdlMultipart(
            @PathVariable String name,
            @RequestParam("file") MultipartFile file,
            @RequestParam(required = false) String dataSourceId
    ) throws IOException {
        String content = new String(file.getBytes(), StandardCharsets.UTF_8);
        return workspaceService.uploadDdl(name, file.getOriginalFilename(), content, dataSourceId);
    }

    @PostMapping(value = "/workspaces/{name}/ddls/text", consumes = MediaType.TEXT_PLAIN_VALUE)
    public ApiDtos.SchemaResponse uploadDdlText(
            @PathVariable String name,
            @RequestParam(defaultValue = "schema.sql") String filename,
            @RequestParam(required = false) String dataSourceId,
            @RequestBody String sqlContent
    ) throws IOException {
        return workspaceService.uploadDdl(name, filename, sqlContent, dataSourceId);
    }

    @GetMapping(value = "/workspaces/{name}/ddls/{filename}", produces = MediaType.TEXT_PLAIN_VALUE)
    public String getDdlContent(@PathVariable String name, @PathVariable String filename) throws IOException {
        return workspaceService.getDdlContent(name, filename);
    }

    @PostMapping(value = "/workspaces/{name}/seed-files", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, Object> uploadSeedFile(
            @PathVariable String name,
            @RequestParam("file") MultipartFile file
    ) throws IOException {
        String saved = workspaceService.uploadSeedFile(
                name, file.getOriginalFilename(), new String(file.getBytes(), StandardCharsets.UTF_8));
        List<String> headers = workspaceService.readCsvHeaders(name, saved);
        return Map.of("seedFile", saved, "headers", headers);
    }

    @PostMapping("/db/test")
    public ApiDtos.DbTestResponse testDb(@RequestBody ApiDtos.DbConnectionRequest req) {
        return workspaceService.testConnection(req);
    }

    @PostMapping("/db/schemas")
    public ApiDtos.DbDiscoverResponse discoverSchemas(@RequestBody ApiDtos.DbConnectionRequest req) {
        return workspaceService.discoverSchemas(req);
    }

    @PostMapping("/db/tables")
    public ApiDtos.DbDiscoverResponse discoverTables(@RequestBody ApiDtos.DbConnectionRequest req) {
        return workspaceService.discoverTables(req);
    }

    @PostMapping("/db/resolve-dependencies")
    public ApiDtos.ResolveDependenciesResponse resolveDependencies(
            @RequestBody ApiDtos.ResolveDependenciesRequest req
    ) {
        return workspaceService.resolveTableDependencies(req);
    }

    @PostMapping("/workspaces/{name}/introspect")
    public ApiDtos.SchemaResponse introspectLiveDb(
            @PathVariable String name,
            @RequestBody ApiDtos.DbConnectionRequest req
    ) throws Exception {
        return workspaceService.introspectLiveDb(name, req);
    }

    @PostMapping("/workspaces/{name}/profile")
    public ProjectConfig profileLiveDb(
            @PathVariable String name,
            @RequestBody ApiDtos.DbConnectionRequest req
    ) throws Exception {
        return workspaceService.profileLiveDb(name, req);
    }

    @PostMapping("/workspaces/{name}/preview")
    public ApiDtos.PreviewResponse previewTable(
            @PathVariable String name,
            @RequestBody ApiDtos.PreviewRequest req
    ) throws IOException {
        return workspaceService.previewTable(name, req);
    }

    @PostMapping("/workspaces/{name}/preview-graph")
    public ApiDtos.GraphPreviewResponse previewConnectedGraph(
            @PathVariable String name,
            @RequestBody(required = false) ApiDtos.GraphPreviewRequest req
    ) throws IOException {
        return workspaceService.previewConnectedGraph(name, req);
    }

    @GetMapping("/workspaces/{name}/detect-pii")
    public List<dev.sdg.core.generator.DataMasker.DetectedPiiColumn> detectPiiColumns(
            @PathVariable String name
    ) throws IOException {
        return workspaceService.detectPiiColumns(name);
    }

    @PostMapping("/workspaces/{name}/copy-mask")
    public ApiDtos.CopyMaskResponse runCopyAndMask(
            @PathVariable String name,
            @RequestBody ApiDtos.CopyMaskRequest req
    ) throws Exception {
        return jobService.runCopyAndMask(name, req);
    }

    @PostMapping("/workspaces/{name}/copy-mask/preview")
    public dev.sdg.exporters.JdbcCopyAndMaskRunner.DryRunPreview previewCopyAndMask(
            @PathVariable String name,
            @RequestBody ApiDtos.CopyMaskPreviewRequest req
    ) throws Exception {
        return jobService.previewCopyAndMask(name, req);
    }

    @PostMapping("/workspaces/{name}/copy-mask/start")
    public ApiDtos.RunStatusResponse startCopyAndMask(
            @PathVariable String name,
            @RequestBody ApiDtos.CopyMaskRequest req,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey
    ) throws Exception {
        return jobService.startCopyAndMaskAsync(name, req, idempotencyKey);
    }

    @PostMapping("/workspaces/{name}/suggest-rules")
    public dev.sdg.core.config.SmartRuleSuggester.SuggestionResult suggestSmartRules(
            @PathVariable String name,
            @RequestParam(defaultValue = "false") boolean apply
    ) throws IOException {
        return workspaceService.suggestSmartRules(name, apply);
    }

    @GetMapping("/workspaces/{name}/export-zip")
    public void exportWorkspaceZip(@PathVariable String name, HttpServletResponse response) throws IOException {
        response.setContentType("application/zip");
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION,
                "attachment; filename=\"" + WorkspaceService.sanitizeWorkspaceName(name) + "-sdg-workspace.zip\"");
        workspaceService.exportWorkspaceZip(name, response.getOutputStream());
    }

    @PostMapping(value = "/workspaces/import-zip", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiDtos.WorkspaceSummary importWorkspaceZip(
            @RequestParam("file") MultipartFile file,
            @RequestParam(required = false) String name
    ) throws IOException {
        String derivedName = (name != null && !name.isBlank())
                ? name
                : (file.getOriginalFilename() != null
                    ? file.getOriginalFilename().replaceAll("(?i)(-sdg-workspace)?\\.zip$", "")
                    : "imported-project");
        return workspaceService.importWorkspaceZip(derivedName, file.getInputStream());
    }

    @GetMapping("/drivers")
    public ApiDtos.DriversResponse listDrivers() throws IOException {
        return workspaceService.listDrivers();
    }

    @PostMapping(value = "/drivers/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ApiDtos.DriversResponse uploadDriverJar(@RequestParam("file") MultipartFile file) throws IOException {
        return workspaceService.uploadDriverJar(file.getOriginalFilename(), file.getBytes());
    }
}
