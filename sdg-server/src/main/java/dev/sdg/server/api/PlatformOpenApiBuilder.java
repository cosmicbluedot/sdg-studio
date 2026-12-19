package dev.sdg.server.api;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Generates the unified OpenAPI 3.1.0 specification covering the canonical {@code /api/v1/**}
 * platform surface (projects, configs, runs, copy-mask, data vending, webhooks, attestations,
 * and server-side secret providers) with zero external Springdoc/Swagger dependencies.
 */
public final class PlatformOpenApiBuilder {

    private PlatformOpenApiBuilder() {}

    public static Map<String, Object> buildSpec() {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("openapi", "3.1.0");
        spec.put("info", Map.of(
                "title", "SDG Studio Platform API",
                "version", "1.0.0",
                "summary", "Constraint-aware synthetic data generation, copy-and-mask migration, TTL-leased test data vending, signed webhooks, and server-side secrets.",
                "license", Map.of("name", "Apache-2.0")
        ));
        spec.put("security", List.of(Map.of("ApiKeyAuth", List.of()), Map.of("BearerAuth", List.of())));
        spec.put("tags", List.of(
                Map.of("name", "Projects", "description", "Project lifecycle, config revisions, and schema introspection"),
                Map.of("name", "Runs", "description", "Asynchronous generation and copy-mask runs, SSE progress, cancellation, and rollback"),
                Map.of("name", "Vending", "description", "Stateless mini-graph vending and atomic TTL-leased checkout pools"),
                Map.of("name", "Webhooks", "description", "Outbound HMAC-SHA256 signed event notifications"),
                Map.of("name", "Security", "description", "Server-side named secret reference provider discovery")
        ));

        Map<String, Object> schemas = buildSchemas();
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
        Map<String, Object> cursorParam = Map.of("name", "cursor", "in", "query", "schema", Map.of("type", "string"));
        Map<String, Object> limitParam = Map.of("name", "limit", "in", "query", "schema", Map.of("type", "integer", "minimum", 1, "maximum", 200));

        Map<String, Object> paths = new LinkedHashMap<>();
        paths.put("/api/v1/projects", Map.of(
                "get", op("Projects", "List projects (cursor paginated)", List.of(cursorParam, limitParam), null,
                        Map.of("200", jsonResp("CursorPage of projects", ref("CursorPage")))),
                "post", op("Projects", "Create a new project", List.of(), jsonBody("CreateProjectRequest"),
                        Map.of("201", jsonResp("Created (Location header set)", ref("ProjectSummary")),
                                "422", merge(problemRef, "Validation error")))
        ));
        paths.put("/api/v1/projects/{project}", Map.of(
                "get", op("Projects", "Get project summary", List.of(pathParam("project")), null,
                        Map.of("200", jsonResp("OK", ref("ProjectSummary")),
                                "404", merge(problemRef, "Not found"))),
                "patch", op("Projects", "Rename project", List.of(pathParam("project")), jsonBody("RenameProjectRequest"),
                        Map.of("200", jsonResp("Renamed", ref("ProjectSummary")),
                                "422", merge(problemRef, "Validation error"))),
                "delete", op("Projects", "Delete project and associated runs/pools/webhooks", List.of(pathParam("project")), null,
                        Map.of("204", Map.of("description", "Deleted")))
        ));
        paths.put("/api/v1/projects/{project}/clone", Map.of(
                "post", op("Projects", "Clone project to a new name", List.of(pathParam("project")), jsonBody("CloneProjectRequest"),
                        Map.of("201", jsonResp("Cloned", ref("ProjectSummary")),
                                "422", merge(problemRef, "Validation error")))
        ));
        paths.put("/api/v1/projects/{project}/config", Map.of(
                "get", op("Projects", "Get project config (returns ETag & X-SDG-Version)", List.of(pathParam("project")), null,
                        Map.of("200", jsonResp("OK", objSchema()))),
                "put", op("Projects", "Save project config (supports If-Match optimistic locking)", List.of(pathParam("project")), jsonBodySchema(objSchema()),
                        Map.of("200", jsonResp("Saved", objSchema()),
                                "409", merge(problemRef, "Version conflict")))
        ));
        paths.put("/api/v1/projects/{project}/schema", Map.of(
                "get", op("Projects", "Get resolved schema, tables, plan, and validation issues", List.of(pathParam("project")), null,
                        Map.of("200", jsonResp("OK", objSchema())))
        ));
        paths.put("/api/v1/projects/{project}/revisions", Map.of(
                "get", op("Projects", "List config revision history", List.of(pathParam("project"), cursorParam, limitParam), null,
                        Map.of("200", jsonResp("CursorPage of revisions", ref("CursorPage"))))
        ));
        paths.put("/api/v1/projects/{project}/revisions/{revNo}/restore", Map.of(
                "post", op("Projects", "Restore a previous config revision", List.of(pathParam("project"), pathParam("revNo")), null,
                        Map.of("200", jsonResp("Restored", objSchema())))
        ));
        paths.put("/api/v1/projects/{project}/runs", Map.of(
                "get", op("Runs", "List runs for a project", List.of(pathParam("project"), cursorParam, limitParam), null,
                        Map.of("200", jsonResp("CursorPage of runs", ref("CursorPage")))),
                "post", op("Runs", "Start an asynchronous synthetic data generation run", List.of(pathParam("project"), idemParam), jsonBody("StartRunRequest"),
                        Map.of("202", jsonResp("Accepted (Location & Retry-After headers set)", ref("RunStatus")),
                                "409", merge(problemRef, "Idempotency-Key payload mismatch"),
                                "429", merge(problemRef, "Concurrency or rate limit exceeded")))
        ));
        paths.put("/api/v1/projects/{project}/copy-mask", Map.of(
                "post", op("Runs", "Start an asynchronous Copy & Mask migration run", List.of(pathParam("project"), idemParam), jsonBody("CopyMaskStartRequest"),
                        Map.of("202", jsonResp("Accepted", ref("RunStatus"))))
        ));
        paths.put("/api/v1/runs", Map.of(
                "get", op("Runs", "List runs across accessible projects", List.of(cursorParam, limitParam), null,
                        Map.of("200", jsonResp("CursorPage of runs", ref("CursorPage"))))
        ));
        paths.put("/api/v1/runs/{runId}", Map.of(
                "get", op("Runs", "Get run status and telemetry", List.of(pathParam("runId")), null,
                        Map.of("200", jsonResp("OK", ref("RunStatus")),
                                "404", merge(problemRef, "Not found")))
        ));
        paths.put("/api/v1/runs/{runId}/cancel", Map.of(
                "post", op("Runs", "Request cooperative cancellation of a running job", List.of(pathParam("runId")), null,
                        Map.of("200", jsonResp("Cancellation recorded", ref("RunStatus"))))
        ));
        paths.put("/api/v1/runs/{runId}/rollback", Map.of(
                "post", op("Runs", "Surgically roll back rows inserted by a JDBC run using its PK manifest", List.of(pathParam("runId")), jsonBody("RollbackRequest"),
                        Map.of("200", jsonResp("Rollback result", ref("RollbackResult"))))
        ));
        paths.put("/api/v1/runs/{runId}/events", Map.of(
                "get", op("Runs", "Subscribe to Server-Sent Events (SSE) progress updates", List.of(pathParam("runId")), null,
                        Map.of("200", Map.of("description", "text/event-stream")))
        ));
        paths.put("/api/v1/runs/{runId}/download-zip", Map.of(
                "get", op("Runs", "Stream all generated artifacts for a run as a ZIP archive", List.of(pathParam("runId")), null,
                        Map.of("200", Map.of("description", "application/zip")))
        ));
        paths.put("/api/v1/runs/{runId}/attestation", Map.of(
                "get", op("Runs", "Download integrity-hashed PII compliance attestation (format=json|markdown|html)", List.of(pathParam("runId")), null,
                        Map.of("200", jsonResp("Attestation certificate", ref("ComplianceAttestation"))))
        ));
        paths.put("/api/v1/projects/{project}/profile/attestation", Map.of(
                "post", op("Projects", "Generate integrity-hashed attestation certificate for a zero-PII profile.json", List.of(pathParam("project")), jsonBodySchema(objSchema()),
                        Map.of("200", jsonResp("Attestation certificate", ref("ComplianceAttestation"))))
        ));
        paths.put("/api/v1/projects/{project}/vend", Map.of(
                "post", op("Vending", "Vend a stateless synthetic mini-graph (JSON, SQL, or CSV)", List.of(pathParam("project"), idemParam), jsonBody("VendRequest"),
                        Map.of("200", jsonResp("Vended payload", ref("VendResponse"))))
        ));
        paths.put("/api/v1/projects/{project}/scenarios", Map.of(
                "get", op("Vending", "List saved vending scenarios and pool depths", List.of(pathParam("project")), null,
                        Map.of("200", jsonResp("OK", arrayOf(ref("VendScenarioSummary"))))),
                "post", op("Vending", "Create a vending scenario", List.of(pathParam("project")), jsonBody("CreateScenarioRequest"),
                        Map.of("201", jsonResp("Created", ref("VendScenarioSummary")),
                                "422", merge(problemRef, "Validation error")))
        ));
        paths.put("/api/v1/projects/{project}/scenarios/{slug}", Map.of(
                "put", op("Vending", "Update a vending scenario", List.of(pathParam("project"), pathParam("slug")), jsonBody("CreateScenarioRequest"),
                        Map.of("200", jsonResp("Updated", ref("VendScenarioSummary")))),
                "delete", op("Vending", "Delete a vending scenario", List.of(pathParam("project"), pathParam("slug")), null,
                        Map.of("204", Map.of("description", "Deleted")))
        ));
        paths.put("/api/v1/projects/{project}/scenarios/{slug}/refill", Map.of(
                "post", op("Vending", "Refill pre-warmed pool entries", List.of(pathParam("project"), pathParam("slug")), jsonBodySchema(Map.of("type", "object", "properties", Map.of("count", Map.of("type", "integer")))),
                        Map.of("200", jsonResp("Refill result", ref("VendRefillResponse"))))
        ));
        paths.put("/api/v1/projects/{project}/scenarios/{slug}/checkout", Map.of(
                "post", op("Vending", "Atomically check out an exclusive TTL-leased slice", List.of(pathParam("project"), pathParam("slug"), idemParam), jsonBody("CheckoutRequest"),
                        Map.of("200", jsonResp("Checked out", ref("CheckoutResponse")),
                                "409", merge(problemRef, "Pool empty")))
        ));
        paths.put("/api/v1/projects/{project}/leases", Map.of(
                "get", op("Vending", "List pool items and leases (cursor paginated)", List.of(pathParam("project"), cursorParam, limitParam), null,
                        Map.of("200", jsonResp("CursorPage of leases", ref("CursorPage"))))
        ));
        paths.put("/api/v1/projects/{project}/leases/{leaseId}/renew", Map.of(
                "post", op("Vending", "Extend an active lease TTL", List.of(pathParam("project"), pathParam("leaseId")), jsonBodySchema(Map.of("type", "object", "properties", Map.of("ttlSeconds", Map.of("type", "integer")))),
                        Map.of("200", jsonResp("Renewed", ref("LeaseView"))))
        ));
        paths.put("/api/v1/projects/{project}/leases/{leaseId}/release", Map.of(
                "post", op("Vending", "Release a lease (with optional surgical DB rollback)", List.of(pathParam("project"), pathParam("leaseId")), jsonBody("ReleaseLeaseRequest"),
                        Map.of("200", jsonResp("Released", ref("ReleaseResponse"))))
        ));
        paths.put("/api/v1/projects/{project}/webhooks", Map.of(
                "get", op("Webhooks", "List registered webhooks (secrets masked)", List.of(pathParam("project")), null,
                        Map.of("200", jsonResp("OK", arrayOf(ref("WebhookView"))))),
                "post", op("Webhooks", "Register an outbound HMAC-SHA256 webhook (secret returned once)", List.of(pathParam("project")), jsonBody("CreateWebhookRequest"),
                        Map.of("201", jsonResp("Created", ref("WebhookView")),
                                "422", merge(problemRef, "Validation error")))
        ));
        paths.put("/api/v1/projects/{project}/webhooks/{webhookId}", Map.of(
                "delete", op("Webhooks", "Delete a webhook", List.of(pathParam("project"), pathParam("webhookId")), null,
                        Map.of("204", Map.of("description", "Deleted")))
        ));
        paths.put("/api/v1/projects/{project}/webhooks/{webhookId}/test", Map.of(
                "post", op("Webhooks", "Send a signed webhook.test ping", List.of(pathParam("project"), pathParam("webhookId")), null,
                        Map.of("200", jsonResp("Delivery outcome", ref("WebhookTestResult"))))
        ));
        paths.put("/api/v1/secrets/providers", Map.of(
                "get", op("Security", "List enabled server-side secret reference providers (env:, file:, vault:, aws-sm:)", List.of(), null,
                        Map.of("200", jsonResp("Enabled secret providers (no secret values)", ref("SecretProvidersResponse"))))
        ));

        spec.put("paths", paths);
        return spec;
    }

    private static Map<String, Object> buildSchemas() {
        Map<String, Object> s = new LinkedHashMap<>();

        s.put("ProblemDetail", Map.of(
                "type", "object",
                "description", "RFC 9457 error payload (application/problem+json)",
                "properties", Map.of(
                        "type", Map.of("type", "string", "format", "uri"),
                        "title", Map.of("type", "string"),
                        "status", Map.of("type", "integer"),
                        "detail", Map.of("type", "string"),
                        "code", Map.of("type", "string"),
                        "requestId", Map.of("type", "string"),
                        "fieldErrors", Map.of("type", "array", "items", Map.of(
                                "type", "object",
                                "properties", Map.of(
                                        "field", Map.of("type", "string"),
                                        "message", Map.of("type", "string")
                                )
                        ))
                )
        ));

        s.put("CursorPage", Map.of(
                "type", "object",
                "properties", Map.of(
                        "data", Map.of("type", "array", "items", Map.of("type", "object")),
                        "nextCursor", Map.of("type", List.of("string", "null")),
                        "hasMore", Map.of("type", "boolean"),
                        "total", Map.of("type", "integer")
                )
        ));

        s.put("SecretProvidersResponse", Map.of(
                "type", "object",
                "description", "Enabled server-side named secret reference backends (zero secret values returned)",
                "properties", Map.of(
                        "envEnabled", Map.of("type", "boolean"),
                        "allowedEnvPrefixes", arrayOf(str()),
                        "fileEnabled", Map.of("type", "boolean"),
                        "filesBaseDir", str(),
                        "vaultEnabled", Map.of("type", "boolean"),
                        "awsSecretsEnabled", Map.of("type", "boolean"),
                        "examples", arrayOf(str())
                )
        ));

        s.put("ProjectSummary", Map.of(
                "type", "object",
                "required", List.of("name", "dialect", "seed", "tableCount"),
                "properties", Map.of(
                        "name", str(),
                        "dialect", str(),
                        "seed", integer(),
                        "ddlFileCount", integer(),
                        "tableCount", integer(),
                        "dataSourceCount", integer(),
                        "sample", bool(),
                        "version", integer(),
                        "myRole", str(),
                        "myPermissions", arrayOf(str())
                )
        ));

        s.put("CreateProjectRequest", Map.of(
                "type", "object",
                "required", List.of("name"),
                "properties", Map.of(
                        "name", str(),
                        "dialect", str(),
                        "seed", integer(),
                        "defaultRows", integer()
                )
        ));

        s.put("RenameProjectRequest", Map.of(
                "type", "object",
                "required", List.of("name"),
                "properties", Map.of("name", str())
        ));

        s.put("CloneProjectRequest", Map.of(
                "type", "object",
                "required", List.of("targetName"),
                "properties", Map.of("targetName", str())
        ));

        s.put("StartRunRequest", Map.of(
                "type", "object",
                "properties", Map.of(
                        "formats", arrayOf(str()),
                        "seedOverride", integer(),
                        "jdbcUrl", str(),
                        "username", str(),
                        "password", str(),
                        "loadMode", str(),
                        "allowProdOverride", bool(),
                        "subsetTables", arrayOf(str()),
                        "includeChildTables", bool(),
                        "bulkLoadMode", str()
                )
        ));

        s.put("CopyMaskStartRequest", Map.of(
                "type", "object",
                "required", List.of("sourceJdbcUrl"),
                "properties", Map.of(
                        "sourceDataSourceId", str(),
                        "sourceJdbcUrl", str(),
                        "sourceUsername", str(),
                        "sourcePassword", str(),
                        "targetJdbcUrl", str(),
                        "targetUsername", str(),
                        "targetPassword", str(),
                        "formats", arrayOf(str()),
                        "fkMode", str(),
                        "seed", integer()
                )
        ));

        s.put("RunStatus", Map.of(
                "type", "object",
                "required", List.of("runId", "workspace", "status", "startedAt", "rowsEmitted"),
                "properties", Map.of(
                        "runId", str(),
                        "workspace", str(),
                        "triggeredBy", str(),
                        "status", str(),
                        "startedAt", str(),
                        "finishedAt", nullableStr(),
                        "formats", arrayOf(str()),
                        "currentTable", nullableStr(),
                        "rowsEmitted", integer(),
                        "error", nullableStr()
                )
        ));

        s.put("RollbackRequest", Map.of(
                "type", "object",
                "properties", Map.of(
                        "jdbcUrl", str(),
                        "username", str(),
                        "password", str(),
                        "chunkSize", integer()
                )
        ));

        s.put("RollbackResult", Map.of(
                "type", "object",
                "required", List.of("runId", "totalDeleted"),
                "properties", Map.of(
                        "runId", str(),
                        "totalDeleted", integer(),
                        "deletedByTable", objSchema()
                )
        ));

        s.put("VendRequest", Map.of(
                "type", "object",
                "properties", Map.of(
                        "rowsPerTable", integer(),
                        "seed", integer(),
                        "subsetTables", arrayOf(str()),
                        "includeChildTables", bool(),
                        "format", str()
                )
        ));

        s.put("VendResponse", Map.of(
                "type", "object",
                "required", List.of("vendId", "workspace", "seed", "format", "qualityPassed"),
                "properties", Map.of(
                        "vendId", str(),
                        "workspace", str(),
                        "seed", integer(),
                        "durationMs", integer(),
                        "format", str(),
                        "qualityPassed", bool(),
                        "truncated", bool(),
                        "replayedFromIdempotencyKey", bool(),
                        "rowCounts", objSchema(),
                        "formattedText", nullableStr()
                )
        ));

        s.put("CreateScenarioRequest", Map.of(
                "type", "object",
                "required", List.of("displayName"),
                "properties", Map.of(
                        "slug", str(),
                        "displayName", str(),
                        "description", nullableStr(),
                        "subsetTables", arrayOf(str()),
                        "includeChildren", bool(),
                        "rowsPerTable", integer(),
                        "outputFormat", str(),
                        "defaultTtlSeconds", integer(),
                        "poolTargetSize", integer(),
                        "autoReplenish", bool()
                )
        ));

        s.put("VendScenarioSummary", Map.of(
                "type", "object",
                "required", List.of("scenario", "counts"),
                "properties", Map.of(
                        "scenario", objSchema(),
                        "counts", Map.of(
                                "type", "object",
                                "properties", Map.of(
                                        "available", integer(),
                                        "checkedOut", integer(),
                                        "consumed", integer(),
                                        "expiredPendingRollback", integer()
                                )
                        )
                )
        ));

        s.put("VendRefillResponse", Map.of(
                "type", "object",
                "required", List.of("scenarioSlug", "added"),
                "properties", Map.of(
                        "scenarioSlug", str(),
                        "added", integer(),
                        "counts", objSchema()
                )
        ));

        s.put("CheckoutRequest", Map.of(
                "type", "object",
                "properties", Map.of(
                        "holder", str(),
                        "ttlSeconds", integer(),
                        "format", str(),
                        "targetJdbc", objSchema()
                )
        ));

        s.put("LeaseView", Map.of(
                "type", "object",
                "required", List.of("leaseId", "scenarioSlug", "projectName", "status", "seed"),
                "properties", Map.of(
                        "leaseId", str(),
                        "scenarioId", str(),
                        "scenarioSlug", str(),
                        "projectName", str(),
                        "status", str(),
                        "seed", integer(),
                        "holder", nullableStr(),
                        "expiresAt", nullableStr()
                )
        ));

        s.put("CheckoutResponse", Map.of(
                "type", "object",
                "required", List.of("lease", "servedFromPool", "format", "qualityPassed"),
                "properties", Map.of(
                        "lease", ref("LeaseView"),
                        "replayedFromIdempotencyKey", bool(),
                        "servedFromPool", bool(),
                        "format", str(),
                        "qualityPassed", bool(),
                        "formattedText", nullableStr()
                )
        ));

        s.put("ReleaseLeaseRequest", Map.of(
                "type", "object",
                "properties", Map.of(
                        "burn", bool(),
                        "skipRollback", bool(),
                        "targetJdbc", objSchema()
                )
        ));

        s.put("ReleaseResponse", Map.of(
                "type", "object",
                "required", List.of("lease", "rolledBackRows", "message"),
                "properties", Map.of(
                        "lease", ref("LeaseView"),
                        "rolledBackRows", integer(),
                        "message", str()
                )
        ));

        s.put("WebhookView", Map.of(
                "type", "object",
                "required", List.of("webhookId", "projectName", "targetUrl", "events", "enabled"),
                "properties", Map.of(
                        "webhookId", str(),
                        "projectName", str(),
                        "targetUrl", str(),
                        "signingSecret", str(),
                        "events", arrayOf(str()),
                        "enabled", bool(),
                        "createdBy", str(),
                        "createdAt", str(),
                        "updatedAt", str()
                )
        ));

        s.put("CreateWebhookRequest", Map.of(
                "type", "object",
                "required", List.of("targetUrl", "events"),
                "properties", Map.of(
                        "targetUrl", str(),
                        "events", arrayOf(str()),
                        "signingSecret", str(),
                        "enabled", bool()
                )
        ));

        s.put("WebhookTestResult", Map.of(
                "type", "object",
                "required", List.of("webhookId", "deliveryId", "delivered", "statusCode", "durationMs"),
                "properties", Map.of(
                        "webhookId", str(),
                        "deliveryId", str(),
                        "delivered", bool(),
                        "statusCode", integer(),
                        "durationMs", integer(),
                        "error", nullableStr()
                )
        ));

        s.put("ComplianceAttestation", Map.of(
                "type", "object",
                "required", List.of("attestationId", "kind", "projectName", "integrityAlgorithm", "integrityDigest"),
                "properties", Map.of(
                        "attestationId", str(),
                        "kind", str(),
                        "projectName", str(),
                        "generatedAt", str(),
                        "integrityAlgorithm", str(),
                        "integrityDigest", str(),
                        "zeroPiiGuaranteed", bool()
                )
        ));

        return s;
    }

    private static Map<String, Object> str() { return Map.of("type", "string"); }
    private static Map<String, Object> nullableStr() { return Map.of("type", List.of("string", "null")); }
    private static Map<String, Object> integer() { return Map.of("type", "integer"); }
    private static Map<String, Object> bool() { return Map.of("type", "boolean"); }
    private static Map<String, Object> objSchema() { return Map.of("type", "object"); }
    private static Map<String, Object> arrayOf(Map<String, Object> item) { return Map.of("type", "array", "items", item); }
    private static Map<String, Object> ref(String name) { return Map.of("$ref", "#/components/schemas/" + name); }

    private static Map<String, Object> jsonResp(String description, Map<String, Object> schema) {
        return Map.of(
                "description", description,
                "content", Map.of("application/json", Map.of("schema", schema))
        );
    }

    private static Map<String, Object> jsonBody(String schemaName) {
        return jsonBodySchema(ref(schemaName));
    }

    private static Map<String, Object> jsonBodySchema(Map<String, Object> schema) {
        return Map.of(
                "required", false,
                "content", Map.of("application/json", Map.of("schema", schema))
        );
    }

    private static Map<String, Object> pathParam(String name) {
        return Map.of("name", name, "in", "path", "required", true, "schema", Map.of("type", "string"));
    }

    private static Map<String, Object> op(
            String tag,
            String summary,
            List<Map<String, Object>> params,
            Map<String, Object> requestBody,
            Map<String, Object> responses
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
