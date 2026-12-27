package dev.sdg.server.api;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static dev.sdg.server.api.PlatformOpenApiSchemas.*;

/**
 * Generates the unified OpenAPI 3.1.0 specification covering the canonical {@code /api/v1/**}
 * platform surface (projects, configs, runs, copy-mask, data vending, webhooks, attestations,
 * profiler, stats/validation, subset/FPE, workspace operations, auth/admin, and secret providers)
 * with zero external Springdoc/Swagger dependencies.
 */
public final class PlatformOpenApiBuilder {

    private PlatformOpenApiBuilder() {}

    public static Map<String, Object> buildSpec() {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("openapi", "3.1.0");
        spec.put("info", Map.of(
                "title", "SDG Studio Platform API",
                "version", "0.11.0",
                "summary", "Constraint-aware synthetic data generation, copy-and-mask migration, zero-PII profiling, TTL-leased data vending, signed webhooks, and server-side secrets.",
                "license", Map.of("name", "Apache-2.0")
        ));
        spec.put("security", List.of(Map.of("ApiKeyAuth", List.of()), Map.of("BearerAuth", List.of())));
        spec.put("tags", List.of(
                tag("Projects", "Project lifecycle, config revisions, and schema introspection"),
                tag("Runs", "Asynchronous generation and copy-mask runs, SSE progress, cancellation, and rollback"),
                tag("Vending", "Stateless mini-graph vending and atomic TTL-leased checkout pools"),
                tag("Webhooks", "Outbound HMAC-SHA256 signed event notifications and delivery outbox"),
                tag("Security", "Server-side named secret reference provider discovery"),
                tag("Profiler", "Zero-PII JDBC/CSV/profile.json statistical profiling, Auto-PII scanning, and schema drift analysis"),
                tag("Stats & Validation", "Live distribution previews, bivariate copula scatter, PSD matrix repair, and draft config validation"),
                tag("Subset & FPE", "Relational subset traversal planning, live row-count estimation, and FPE previews"),
                tag("Workspace & Schema Operations", "DDL uploads, data sources, logical mappings, YAML authoring, previews, introspection, and metadata"),
                tag(PlatformOpenApiStudioPaths.STUDIO_TAG, PlatformOpenApiStudioPaths.STUDIO_TAG_DESCRIPTION),
                tag("Auth & Admin", "Authentication session identity, scoped API tokens, project RBAC memberships, and admin portal")
        ));
        Map<String, Object> schemas = PlatformOpenApiSchemas.buildSchemas();
        PlatformOpenApiStudioPaths.registerSchemas(schemas);
        spec.put("components", Map.of(
                "securitySchemes", Map.of(
                        "ApiKeyAuth", Map.of("type", "apiKey", "in", "header", "name", "X-SDG-API-Key"),
                        "BearerAuth", Map.of("type", "http", "scheme", "bearer", "bearerFormat", "JWT or sdg_pat_*")
                ),
                "schemas", schemas
        ));

        Map<String, Object> problemRef = Map.of("content", Map.of(
                "application/problem+json", Map.of("schema", ref("ProblemDetail"))
        ));
        Map<String, Object> idemParam = Map.of(
                "name", "Idempotency-Key", "in", "header", "required", false,
                "description", "Client-supplied key to safely retry mutating requests without duplicate execution.",
                "schema", Map.of("type", "string", "maxLength", 128)
        );
        Map<String, Object> cursorParam = queryParam("cursor", str());
        Map<String, Object> limitParam = Map.of(
                "name", "limit", "in", "query",
                "schema", Map.of("type", "integer", "minimum", 1, "maximum", 200)
        );

        Map<String, Object> paths = new LinkedHashMap<>();
        addProjectAndRunPaths(paths, problemRef, idemParam, cursorParam, limitParam);
        addVendingAndWebhookPaths(paths, problemRef, idemParam, cursorParam, limitParam);
        addProfilerStatsAndSubsetPaths(paths);
        addWorkspaceAndAdminPaths(paths, problemRef, limitParam);
        PlatformOpenApiStudioPaths.registerPaths(paths, problemRef);
        spec.put("paths", paths);
        return spec;
    }

    private static void addProjectAndRunPaths(
            Map<String, Object> paths, Map<String, Object> problemRef,
            Map<String, Object> idemParam, Map<String, Object> cursorParam, Map<String, Object> limitParam
    ) {
        List<Map<String, Object>> proj = List.of(pathParam("project"));
        List<Map<String, Object>> run = List.of(pathParam("runId"));
        paths.put("/api/v1/projects", Map.of(
                "get", op("Projects", "List projects (cursor paginated)", List.of(cursorParam, limitParam), null,
                        Map.of("200", jsonResp("CursorPage of projects", ref("CursorPage")))),
                "post", op("Projects", "Create a new project", List.of(), jsonBody("CreateProjectRequest"),
                        Map.of("201", jsonResp("Created (Location header set)", ref("ProjectSummary")),
                                "422", merge(problemRef, "Validation error")))
        ));
        paths.put("/api/v1/projects/{project}", Map.of(
                "get", op("Projects", "Get project summary", proj, null,
                        Map.of("200", jsonResp("OK", ref("ProjectSummary")), "404", merge(problemRef, "Not found"))),
                "patch", op("Projects", "Rename project", proj, jsonBody("RenameProjectRequest"),
                        Map.of("200", jsonResp("Renamed", ref("ProjectSummary")), "422", merge(problemRef, "Validation error"))),
                "delete", op("Projects", "Delete project and associated runs/pools/webhooks", proj, null,
                        Map.of("204", Map.of("description", "Deleted")))
        ));
        paths.put("/api/v1/projects/{project}/clone", Map.of(
                "post", op("Projects", "Clone project to a new name", proj, jsonBody("CloneProjectRequest"),
                        Map.of("201", jsonResp("Cloned", ref("ProjectSummary")), "422", merge(problemRef, "Validation error")))
        ));
        paths.put("/api/v1/projects/{project}/config", Map.of(
                "get", op("Projects", "Get project config (returns ETag & X-SDG-Version)", proj, null,
                        Map.of("200", jsonResp("OK", ref("ProjectConfigDocument")))),
                "put", op("Projects", "Save project config (supports If-Match optimistic locking)",
                        List.of(pathParam("project"), queryParam("expectedVersion", integer()), queryParam("summary", str())),
                        jsonBody("ProjectConfigDocument"),
                        Map.of("200", jsonResp("Saved", ref("ProjectConfigDocument")), "409", merge(problemRef, "Version conflict")))
        ));
        get(paths, "/api/v1/projects/{project}/schema", "Projects", "Get resolved schema, tables, plan, and validation issues",
                proj, jsonResp("OK", ref("ProjectSchemaResponse")));
        get(paths, "/api/v1/projects/{project}/revisions", "Projects", "List config revision history",
                List.of(pathParam("project"), cursorParam, limitParam), jsonResp("CursorPage of revisions", ref("CursorPage")));
        paths.put("/api/v1/projects/{project}/revisions/{revNo}", Map.of(
                "get", op("Projects", "Get a specific config revision snapshot", List.of(pathParam("project"), pathParam("revNo")), null,
                        Map.of("200", jsonResp("Revision snapshot", ref("ConfigRevisionView")), "404", merge(problemRef, "Not found")))
        ));
        post(paths, "/api/v1/projects/{project}/revisions/{revNo}/restore", "Projects", "Restore a previous config revision",
                List.of(pathParam("project"), pathParam("revNo")), null, jsonResp("Restored", ref("ProjectConfigDocument")));
        paths.put("/api/v1/projects/{project}/runs", Map.of(
                "get", op("Runs", "List runs for a project", List.of(pathParam("project"), cursorParam, limitParam), null,
                        Map.of("200", jsonResp("CursorPage of runs", ref("CursorPage")))),
                "post", op("Runs", "Start an asynchronous synthetic data generation run", List.of(pathParam("project"), idemParam), jsonBody("StartRunRequest"),
                        Map.of("202", jsonResp("Accepted (Location & Retry-After headers set)", ref("RunStatus")),
                                "409", merge(problemRef, "Idempotency-Key payload mismatch"),
                                "429", merge(problemRef, "Concurrency or rate limit exceeded")))
        ));
        paths.put("/api/v1/projects/{project}/copy-mask", Map.of(
                "post", op("Runs", "Start an asynchronous Copy & Mask migration run", List.of(pathParam("project"), idemParam),
                        jsonBody("CopyMaskStartRequest"), Map.of("202", jsonResp("Accepted", ref("RunStatus"))))
        ));
        post(paths, "/api/v1/projects/{project}/copy-mask/policy-report", "Runs",
                "Evaluate live schema PII masking policy gate, exemptions, and FK coherence drift",
                proj, jsonBody("CopyMaskPolicyReportRequest"),
                jsonResp("PII policy gate report", ref("PiiPolicyReport")));
        get(paths, "/api/v1/runs", "Runs", "List runs across accessible projects",
                List.of(cursorParam, limitParam), jsonResp("CursorPage of runs", ref("CursorPage")));
        paths.put("/api/v1/runs/{runId}", Map.of(
                "get", op("Runs", "Get run status and telemetry", run, null,
                        Map.of("200", jsonResp("OK", ref("RunStatus")), "404", merge(problemRef, "Not found")))
        ));
        post(paths, "/api/v1/runs/{runId}/cancel", "Runs", "Request cooperative cancellation of a running or pending job",
                run, null, jsonResp("Cancellation recorded", ref("RunStatus")));
        paths.put("/api/v1/runs/{runId}/approve", Map.of(
                "post", op("Runs", "Approve a four-eyes APPROVAL_PENDING run and dispatch execution",
                        run, jsonBody("ApproveRunRequest"),
                        Map.of("200", jsonResp("Approved and dispatched", ref("RunStatus")),
                                "403", merge(problemRef, "Four-eyes self-approval or missing JOB_APPROVE"),
                                "409", merge(problemRef, "Run is not pending approval"),
                                "429", merge(problemRef, "Concurrency quota exceeded")))
        ));
        paths.put("/api/v1/runs/{runId}/reject", Map.of(
                "post", op("Runs", "Reject a four-eyes APPROVAL_PENDING run",
                        run, jsonBody("RejectRunRequest"),
                        Map.of("200", jsonResp("Rejected", ref("RunStatus")),
                                "409", merge(problemRef, "Run is not pending approval")))
        ));
        get(paths, "/api/v1/approvals/pending", "Runs", "List runs awaiting four-eyes approval",
                List.of(queryParam("project", str())), jsonResp("Pending approvals", arrayOf(ref("ApprovalPending"))));
        get(paths, "/api/v1/projects/{project}/quotas", "Runs", "Get active run concurrency quota status for a project",
                proj, jsonResp("Project quota status", ref("ConcurrencyQuotaStatus")));
        post(paths, "/api/v1/runs/{runId}/rollback", "Runs", "Surgically roll back rows inserted by a JDBC run using its PK manifest",
                run, jsonBody("RollbackRequest"), jsonResp("Rollback result", ref("RollbackResult")));
        get(paths, "/api/v1/runs/{runId}/events", "Runs", "Subscribe to Server-Sent Events (SSE) progress updates",
                run, Map.of("description", "text/event-stream"));
        get(paths, "/api/v1/runs/{runId}/download-zip", "Runs", "Stream all generated artifacts for a run as a ZIP archive",
                run, Map.of("description", "application/zip"));
        List<Map<String, Object>> runFileParams = List.of(
                pathParam("runId"),
                pathParam("path"),
                queryParam("maxBytes", integer())
        );
        paths.put("/api/v1/runs/{runId}/files/{path}", Map.of(
                "get", op("Runs", "Stream a generated run artifact (supports RFC 9110 Range 206/416 and maxBytes preview)",
                        runFileParams, null, Map.of(
                                "200", Map.of("description", "Full artifact stream or bounded maxBytes preview"),
                                "206", Map.of("description", "Partial byte range slice"),
                                "416", Map.of("description", "Unsatisfiable byte range"))),
                "head", op("Runs", "Fetch artifact metadata headers (Accept-Ranges, ETag, Content-Length, Content-Type)",
                        List.of(pathParam("runId"), pathParam("path")), null,
                        Map.of("200", Map.of("description", "Artifact metadata headers")))
        ));
        get(paths, "/api/v1/runs/{runId}/parquet-preview", "Runs",
                "Read schema, row-group metadata, and bounded sample rows from a Parquet run artifact via byte-range streaming",
                List.of(pathParam("runId"), queryParam("file", str()), queryParam("limit", integer())),
                jsonResp("Bounded Parquet artifact preview", ref("ParquetPreviewResponse")));
        get(paths, "/api/v1/runs/{runId}/attestation", "Runs", "Download integrity-hashed PII compliance attestation (format=json|markdown|html)",
                run, jsonResp("Attestation certificate", ref("ComplianceAttestation")));
        post(paths, "/api/v1/projects/{project}/profile/attestation", "Projects",
                "Generate integrity-hashed attestation certificate for a zero-PII profile.json",
                List.of(pathParam("project"), queryParam("format", enumStr("json", "markdown", "html"))),
                jsonBody("StatisticalProfileDocument"), jsonResp("Attestation certificate", ref("ComplianceAttestation")));
    }

    private static void addVendingAndWebhookPaths(
            Map<String, Object> paths, Map<String, Object> problemRef,
            Map<String, Object> idemParam, Map<String, Object> cursorParam, Map<String, Object> limitParam
    ) {
        List<Map<String, Object>> proj = List.of(pathParam("project"));
        List<Map<String, Object>> projSlug = List.of(pathParam("project"), pathParam("slug"));
        List<Map<String, Object>> projLease = List.of(pathParam("project"), pathParam("leaseId"));
        List<Map<String, Object>> projHook = List.of(pathParam("project"), pathParam("webhookId"));

        post(paths, "/api/v1/projects/{project}/vend", "Vending", "Vend a stateless synthetic mini-graph (JSON, SQL, or CSV)",
                List.of(pathParam("project"), idemParam), jsonBody("VendRequest"), jsonResp("Vended payload", ref("VendResponse")));
        paths.put("/api/v1/projects/{project}/scenarios", Map.of(
                "get", op("Vending", "List saved vending scenarios and pool depths", proj, null,
                        Map.of("200", jsonResp("OK", arrayOf(ref("VendScenarioSummary"))))),
                "post", op("Vending", "Create a vending scenario", proj, jsonBody("CreateScenarioRequest"),
                        Map.of("201", jsonResp("Created", ref("VendScenarioSummary")), "422", merge(problemRef, "Validation error")))
        ));
        paths.put("/api/v1/projects/{project}/scenarios/{slug}", Map.of(
                "put", op("Vending", "Update a vending scenario", projSlug, jsonBody("CreateScenarioRequest"),
                        Map.of("200", jsonResp("Updated", ref("VendScenarioSummary")))),
                "delete", op("Vending", "Delete a vending scenario", projSlug, null, Map.of("204", Map.of("description", "Deleted")))
        ));
        post(paths, "/api/v1/projects/{project}/scenarios/{slug}/refill", "Vending", "Refill pre-warmed pool entries",
                projSlug, jsonBodySchema(obj(Map.of("count", integer()))), jsonResp("Refill result", ref("VendRefillResponse")));
        paths.put("/api/v1/projects/{project}/scenarios/{slug}/checkout", Map.of(
                "post", op("Vending", "Atomically check out an exclusive TTL-leased slice",
                        List.of(pathParam("project"), pathParam("slug"), idemParam), jsonBody("CheckoutRequest"),
                        Map.of("200", jsonResp("Checked out", ref("CheckoutResponse")), "409", merge(problemRef, "Pool empty")))
        ));
        get(paths, "/api/v1/projects/{project}/leases", "Vending", "List pool items and leases (cursor paginated)",
                List.of(pathParam("project"), cursorParam, limitParam), jsonResp("CursorPage of leases", ref("CursorPage")));
        post(paths, "/api/v1/projects/{project}/leases/{leaseId}/renew", "Vending", "Extend an active lease TTL",
                projLease, jsonBodySchema(obj(Map.of("ttlSeconds", integer()))), jsonResp("Renewed", ref("LeaseView")));
        post(paths, "/api/v1/projects/{project}/leases/{leaseId}/release", "Vending", "Release a lease (with optional surgical DB rollback)",
                projLease, jsonBody("ReleaseLeaseRequest"), jsonResp("Released", ref("ReleaseResponse")));
        paths.put("/api/v1/projects/{project}/webhooks", Map.of(
                "get", op("Webhooks", "List registered webhooks (secrets masked)", proj, null,
                        Map.of("200", jsonResp("OK", arrayOf(ref("WebhookView"))))),
                "post", op("Webhooks", "Register an outbound HMAC-SHA256 webhook (secret returned once)", proj, jsonBody("CreateWebhookRequest"),
                        Map.of("201", jsonResp("Created", ref("WebhookView")), "422", merge(problemRef, "Validation error")))
        ));
        delete(paths, "/api/v1/projects/{project}/webhooks/{webhookId}", "Webhooks", "Delete a webhook",
                projHook, "204", Map.of("description", "Deleted"));
        post(paths, "/api/v1/projects/{project}/webhooks/{webhookId}/test", "Webhooks", "Send a signed webhook.test ping",
                projHook, null, jsonResp("Delivery outcome", ref("WebhookTestResult")));
        get(paths, "/api/v1/projects/{project}/webhooks/{webhookId}/deliveries", "Webhooks",
                "List recent outbound delivery attempts for a webhook",
                List.of(pathParam("project"), pathParam("webhookId"), limitParam),
                jsonResp("Recent webhook deliveries", arrayOf(ref("WebhookDeliveryView"))));
        get(paths, "/api/v1/secrets/providers", "Security",
                "List enabled server-side secret reference providers (env:, file:, vault:, aws-sm:)",
                List.of(), jsonResp("Enabled secret providers (no secret values)", ref("SecretProvidersResponse")));
    }

    private static void addProfilerStatsAndSubsetPaths(Map<String, Object> paths) {
        List<Map<String, Object>> byName = List.of(pathParam("name"));
        String n = "/api/v1/projects/{name}";
        Map<String, Object> profileResp = jsonResp("Zero-PII profile and draft config", profileResponseSchema());
        post(paths, n + "/profile/jdbc", "Profiler", "Profile a live JDBC database with Zero-PII privacy controls",
                byName, jsonBodySchema(jdbcProfileRequestSchema()), profileResp);
        post(paths, n + "/profile/csv", "Profiler", "Profile uploaded CSV files in streaming mode without storing raw rows",
                List.of(pathParam("name"), queryParam("table", str())), multipartBody(), profileResp);
        post(paths, n + "/profile/import", "Profiler", "Import an air-gapped zero-PII profile.json artifact",
                byName, jsonBodySchema(importProfileRequestSchema()), profileResp);
        post(paths, n + "/pii/scan", "Profiler", "Classify schema columns for PII sensitivity and masking strategies",
                byName, null, jsonResp("PII findings", obj(List.of("findings"), Map.of("findings", arrayOf(objSchema())))));
        post(paths, n + "/pii/apply", "Profiler", "Apply Auto-PII generation and masking rules to a draft config",
                byName, jsonBodySchema(applyPiiRequestSchema()),
                jsonResp("Updated draft config and validation issues", autoPiiResponseSchema()));
        post(paths, n + "/schema/drift-impact", "Profiler", "Analyze configured rules impacted by a schema diff",
                byName, jsonBodySchema(obj(Map.of("diff", objSchema(), "config", ref("ProjectConfigDocument")))),
                jsonResp("Impacted rules", arrayOf(objSchema())));
        post(paths, n + "/schema/drift-heal", "Profiler", "Auto-heal broken draft config references after schema drift",
                byName, jsonBodySchema(obj(Map.of("config", ref("ProjectConfigDocument")))),
                jsonResp("Healed draft config result", objSchema()));

        String stats = "Stats & Validation";
        post(paths, "/api/stats/preview-curve", stats, "Preview univariate distribution curve and sample values",
                List.of(), jsonBodySchema(previewCurveRequestSchema()), jsonResp("Distribution curve and samples", objSchema()));
        post(paths, "/api/stats/preview-scatter", stats, "Preview bivariate Gaussian/t-copula scatter plot",
                List.of(), jsonBodySchema(previewScatterRequestSchema()), jsonResp("Bivariate scatter points", objSchema()));
        post(paths, "/api/stats/fit-samples", stats, "Fit candidate probability distributions to numeric samples", List.of(),
                jsonBodySchema(obj(List.of("samples"), Map.of("samples", arrayOf(num()), "discrete", bool()))),
                jsonResp("Best-fit distribution and suggested rule", fitSamplesResponseSchema()));
        post(paths, "/api/stats/preview-drift", stats, "Simulate AR(1) / mean-reverting time-series drift paths",
                List.of(), jsonBodySchema(objSchema()), jsonResp("Simulated drift paths", objSchema()));
        post(paths, "/api/stats/repair-matrix", stats, "Project a correlation matrix to the nearest PSD matrix", List.of(),
                jsonBodySchema(obj(Map.of("variables", arrayOf(str()), "correlations", arrayOf(objSchema())))),
                jsonResp("Repaired correlation matrix", repairMatrixResponseSchema()));
        post(paths, n + "/validate", stats, "Validate saved or draft project config against its schema",
                byName, jsonBody("ProjectConfigDocument"), jsonResp("Validation diagnostics", arrayOf(ref("ValidationIssue"))));
        post(paths, n + "/validate/apply-fix", stats, "Apply a deterministic quick-fix remediation to a draft config", byName,
                jsonBodySchema(obj(List.of("quickFix"), Map.of("config", ref("ProjectConfigDocument"), "quickFix", objSchema()))),
                jsonResp("Updated draft config and remaining issues", applyFixResponseSchema()));

        String subset = "Subset & FPE";
        post(paths, n + "/subset/plan", subset, "Compute static two-phase relational subset traversal plan", byName,
                jsonBodySchema(obj(List.of("subset"), Map.of("subset", objSchema(),
                        "dataSourceId", nullableStr(), "configOverride", ref("ProjectConfigDocument")))),
                jsonResp("Static subset plan", objSchema()));
        post(paths, n + "/subset/estimate", subset, "Estimate live read-only subset row counts (returns zero raw keys)",
                byName, jsonBodySchema(subsetEstimateRequestSchema()), jsonResp("Aggregate row-count estimate", objSchema()));
        post(paths, n + "/mask/fpe-preview", subset, "Preview deterministic FPE round-trip masking in memory",
                byName, jsonBodySchema(fpePreviewRequestSchema()), jsonResp("FPE round-trip preview rows", objSchema()));
    }

    private static void addWorkspaceAndAdminPaths(
            Map<String, Object> paths, Map<String, Object> problemRef, Map<String, Object> limitParam
    ) {
        String ws = "Workspace & Schema Operations";
        List<Map<String, Object>> proj = List.of(pathParam("project"));
        Map<String, Object> schemaOk = jsonResp("Updated schema", ref("ProjectSchemaResponse"));

        paths.put("/api/v1/projects/{project}/config/yaml", Map.of(
                "get", op(ws, "Get project configuration as raw YAML (returns ETag & X-SDG-Version)", proj, null,
                        Map.of("200", Map.of("description", "text/plain YAML configuration"))),
                "put", op(ws, "Save raw YAML configuration (supports If-Match optimistic locking)",
                        List.of(pathParam("project"), queryParam("expectedVersion", integer()), queryParam("summary", str())),
                        textBody(), Map.of("200", jsonResp("Saved", ref("ProjectConfigDocument")), "409", merge(problemRef, "Version conflict")))
        ));
        post(paths, "/api/v1/projects/{project}/datasources", ws, "Add a named data source to a multi-source project",
                proj, jsonBodySchema(obj(Map.of("id", str(), "name", str(), "dialect", str()))), schemaOk);
        delete(paths, "/api/v1/projects/{project}/datasources/{dsId}", ws, "Remove a named data source from a project",
                List.of(pathParam("project"), pathParam("dsId")), "200", schemaOk);
        post(paths, "/api/v1/projects/{project}/mappings", ws, "Add a logical foreign-key mapping",
                proj, jsonBodySchema(objSchema()), schemaOk);
        delete(paths, "/api/v1/projects/{project}/mappings/{mappingName}", ws, "Remove a logical foreign-key mapping",
                List.of(pathParam("project"), pathParam("mappingName")), "200", schemaOk);
        post(paths, "/api/v1/projects/{project}/ddls", ws, "Upload a SQL DDL file (multipart/form-data) and re-parse schema",
                List.of(pathParam("project"), queryParam("dataSourceId", str())), multipartBody(), schemaOk);
        post(paths, "/api/v1/projects/{project}/ddls/text", ws, "Upload SQL DDL text and re-parse schema",
                List.of(pathParam("project"), queryParam("filename", str()), queryParam("dataSourceId", str())), textBody(), schemaOk);
        get(paths, "/api/v1/projects/{project}/ddls/{filename}", ws, "Fetch raw SQL DDL file contents",
                List.of(pathParam("project"), pathParam("filename")), Map.of("description", "text/plain SQL DDL"));
        post(paths, "/api/v1/projects/{project}/preview", ws, "Generate an in-memory sample row preview for a single table",
                proj, jsonBodySchema(obj(Map.of("table", str(), "sampleSize", integer(), "configOverride", ref("ProjectConfigDocument")))),
                jsonResp("Preview rows", previewResponseSchema()));
        post(paths, "/api/v1/projects/{project}/preview-graph", ws, "Generate a referentially consistent connected mini-graph preview",
                proj, jsonBodySchema(obj(Map.of("rowsPerTable", integer(), "subsetTables", arrayOf(str()), "includeChildTables", bool()))),
                jsonResp("Connected graph preview", obj(List.of("tables"), Map.of("tables", arrayOf(objSchema())))));
        get(paths, "/api/v1/projects/{project}/detect-pii", ws, "Detect likely PII columns from schema metadata",
                proj, jsonResp("Detected PII columns", arrayOf(objSchema())));
        post(paths, "/api/v1/projects/{project}/suggest-rules", ws, "Suggest smart semantic column rules (set apply=true to persist)",
                List.of(pathParam("project"), queryParam("apply", bool())), null, jsonResp("Suggested rules result", objSchema()));
        post(paths, "/api/v1/projects/{project}/introspect", ws, "Introspect live JDBC database schema into the project",
                proj, jsonBodySchema(objSchema()), schemaOk);
        post(paths, "/api/v1/projects/{project}/profile", ws, "Profile live database statistics and merge inferred rules into project config",
                proj, jsonBodySchema(objSchema()), jsonResp("Updated config", ref("ProjectConfigDocument")));
        get(paths, "/api/v1/projects/{project}/export-zip", ws, "Export project DDLs, config YAML, and seed files as a ZIP archive",
                proj, Map.of("description", "application/zip"));
        post(paths, "/api/v1/projects/import-zip", ws, "Import a portable project ZIP archive",
                List.of(queryParam("name", str())), multipartBody(), jsonResp("Imported project summary", ref("ProjectSummary")));
        get(paths, "/api/v1/projects/{project}/audit", ws, "List recent project compliance audit events",
                List.of(pathParam("project"), limitParam), jsonResp("Project audit events", arrayOf(objSchema())));
        get(paths, "/api/metadata", ws, "Get supported dialects, schema import/export formats, warehouse targets, generator types, table modes, storage mode, and presets",
                List.of(), jsonResp("Server metadata", ref("WorkspaceMetadataResponse")));
        get(paths, "/api/drivers", ws, "List JDBC driver availability, bulk loader capabilities, and uploaded JARs",
                List.of(), jsonResp("Driver catalog", driversResponseSchema()));

        String auth = "Auth & Admin";
        get(paths, "/api/auth/me", auth, "Get current authenticated session identity, permissions, and auth mode",
                List.of(), jsonResp("Session identity", objSchema()));
        paths.put("/api/tokens", Map.of(
                "get", op(auth, "List API tokens (hashes never returned)", List.of(), null,
                        Map.of("200", jsonResp("API tokens", arrayOf(objSchema())))),
                "post", op(auth, "Mint a scoped CI/CD API token (secret returned once)", List.of(),
                        jsonBodySchema(obj(List.of("tokenName"), Map.of("tokenName", str(),
                                "projectScope", nullableStr(), "role", str(), "expiresInDays", integer()))),
                        Map.of("200", jsonResp("Created API token", objSchema())))
        ));
        delete(paths, "/api/tokens/{tokenId}", auth, "Revoke an API token",
                List.of(pathParam("tokenId")), "200", Map.of("description", "Token revoked"));
        paths.put("/api/v1/projects/{name}/memberships", Map.of(
                "get", op(auth, "List project RBAC user/group memberships and caller role capabilities", List.of(pathParam("name")), null,
                        Map.of("200", jsonResp("Project memberships", objSchema()))),
                "post", op(auth, "Grant or update a project RBAC role for a user or group", List.of(pathParam("name")),
                        jsonBodySchema(obj(List.of("principalType", "principalId", "role"),
                                Map.of("principalType", str(), "principalId", str(), "role", str()))),
                        Map.of("200", jsonResp("Saved membership", objSchema())))
        ));
        delete(paths, "/api/v1/projects/{name}/memberships/{membershipId}", auth, "Revoke a project RBAC membership",
                List.of(pathParam("name"), pathParam("membershipId")), "200", Map.of("description", "Membership revoked"));
        get(paths, "/api/admin/overview", auth, "Get scoped Admin Portal overview (projects, users, teams, audit events, tokens)",
                List.of(), jsonResp("Admin overview", objSchema()));
        get(paths, "/api/admin/audit", auth, "Search paginated compliance audit log across administered projects",
                List.of(queryParam("q", str()), queryParam("category", str()), queryParam("page", integer()), queryParam("size", integer())),
                jsonResp("Paginated audit events", objSchema()));
        get(paths, "/api/admin/kms/status", auth, "Get active KMS provider, signing key, and secret keyring posture",
                List.of(), jsonResp("KMS status", ref("KmsStatus")));
        post(paths, "/api/admin/audit/verify", auth, "Verify tamper-evident SHA-256 hash chain and KMS checkpoints",
                List.of(), null, jsonResp("Audit chain verification result", ref("AuditVerificationResult")));
        get(paths, "/api/admin/audit/export", auth, "Export hash-chained audit logs in OCSF v1.1, ArcSight CEF, or JSON format",
                List.of(queryParam("format", enumStr("ocsf", "cef", "json")), queryParam("since", str()), queryParam("limit", integer())),
                Map.of("description", "OCSF/JSON or CEF audit log export"));
        post(paths, "/api/admin/retention/gc", auth, "Trigger artifact retention garbage collection (supports dryRun=true)",
                List.of(queryParam("dryRun", bool())), null, jsonResp("Retention GC report", ref("RetentionGcReport")));
        get(paths, "/api/admin/retention/status", auth, "Get artifact retention policy configuration and last GC report",
                List.of(), jsonResp("Retention status", ref("RetentionStatus")));
        get(paths, "/api/admin/ops/quotas", auth, "Get cluster-wide and per-project active run concurrency quotas",
                List.of(), jsonResp("Cluster quota status", ref("ConcurrencyQuotaStatus")));
        get(paths, "/api/admin/support-bundle", auth, "Download scrubbed diagnostic ZIP support bundle",
                List.of(), Map.of("description", "application/zip"));
    }

    private static Map<String, Object> tag(String name, String description) { return Map.of("name", name, "description", description); }
    private static void get(Map<String, Object> paths, String path, String tag, String summary,
                            List<Map<String, Object>> params, Map<String, Object> resp200) {
        paths.put(path, Map.of("get", op(tag, summary, params, null, Map.of("200", resp200))));
    }
    private static void post(Map<String, Object> paths, String path, String tag, String summary,
                             List<Map<String, Object>> params, Map<String, Object> body, Map<String, Object> resp200) {
        paths.put(path, Map.of("post", op(tag, summary, params, body, Map.of("200", resp200))));
    }
    private static void delete(Map<String, Object> paths, String path, String tag, String summary,
                               List<Map<String, Object>> params, String code, Map<String, Object> resp) {
        paths.put(path, Map.of("delete", op(tag, summary, params, null, Map.of(code, resp))));
    }
    private static Map<String, Object> jsonResp(String desc, Map<String, Object> schema) {
        return Map.of("description", desc, "content", Map.of("application/json", Map.of("schema", schema)));
    }
    private static Map<String, Object> jsonBody(String schemaName) { return jsonBodySchema(ref(schemaName)); }
    private static Map<String, Object> jsonBodySchema(Map<String, Object> schema) {
        return Map.of("required", false, "content", Map.of("application/json", Map.of("schema", schema)));
    }
    private static Map<String, Object> textBody() { return Map.of("required", true, "content", Map.of("text/plain", Map.of("schema", str()))); }
    private static Map<String, Object> multipartBody() { return Map.of("required", true, "content", Map.of("multipart/form-data", Map.of("schema", objSchema()))); }
    private static Map<String, Object> pathParam(String name) { return Map.of("name", name, "in", "path", "required", true, "schema", str()); }
    private static Map<String, Object> queryParam(String name, Map<String, Object> schema) { return Map.of("name", name, "in", "query", "schema", schema); }
    private static Map<String, Object> op(
            String tag, String summary, List<Map<String, Object>> params,
            Map<String, Object> requestBody, Map<String, Object> responses
    ) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tags", List.of(tag));
        m.put("summary", summary);
        if (params != null && !params.isEmpty()) m.put("parameters", params);
        if (requestBody != null) m.put("requestBody", requestBody);
        m.put("responses", responses);
        return m;
    }
    private static Map<String, Object> merge(Map<String, Object> base, String description) {
        Map<String, Object> m = new LinkedHashMap<>(base);
        m.put("description", description);
        return m;
    }
}
