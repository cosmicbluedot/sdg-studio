package dev.sdg.server.api;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Generates the unified OpenAPI 3.1.0 specification covering the canonical {@code /api/v1/**}
 * platform surface (projects, configs, runs, copy-mask, data vending, and signed webhooks)
 * with zero external Springdoc/Swagger dependencies.
 */
public final class PlatformOpenApiBuilder {

    private PlatformOpenApiBuilder() {}

    public static Map<String, Object> buildSpec() {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("openapi", "3.1.0");
        spec.put("info", Map.of(
                "title", "SDG Studio Platform API",
                "version", "1.0.0",
                "summary", "Constraint-aware synthetic data generation, copy-and-mask migration, TTL-leased test data vending, and signed webhooks.",
                "license", Map.of("name", "Apache-2.0")
        ));
        spec.put("security", List.of(Map.of("ApiKeyAuth", List.of()), Map.of("BearerAuth", List.of())));
        spec.put("tags", List.of(
                Map.of("name", "Projects", "description", "Project lifecycle, config revisions, and schema introspection"),
                Map.of("name", "Runs", "description", "Asynchronous generation and copy-mask runs, SSE progress, cancellation, and rollback"),
                Map.of("name", "Vending", "description", "Stateless mini-graph vending and atomic TTL-leased checkout pools"),
                Map.of("name", "Webhooks", "description", "Outbound HMAC-SHA256 signed event notifications")
        ));

        Map<String, Object> schemas = new LinkedHashMap<>();
        schemas.put("ProblemDetail", Map.of(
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
        schemas.put("CursorPage", Map.of(
                "type", "object",
                "properties", Map.of(
                        "data", Map.of("type", "array", "items", Map.of("type", "object")),
                        "nextCursor", Map.of("type", List.of("string", "null")),
                        "hasMore", Map.of("type", "boolean"),
                        "total", Map.of("type", "integer")
                )
        ));
        schemas.put("SecretProvidersResponse", Map.of(
                "type", "object",
                "description", "Enabled server-side named secret reference backends (zero secret values returned)",
                "properties", Map.of(
                        "envEnabled", Map.of("type", "boolean"),
                        "allowedEnvPrefixes", Map.of("type", "array", "items", Map.of("type", "string")),
                        "fileEnabled", Map.of("type", "boolean"),
                        "filesBaseDir", Map.of("type", "string"),
                        "vaultEnabled", Map.of("type", "boolean"),
                        "awsSecretsEnabled", Map.of("type", "boolean"),
                        "examples", Map.of("type", "array", "items", Map.of("type", "string"))
                )
        ));

        spec.put("components", Map.of(
                "securitySchemes", Map.of(
                        "ApiKeyAuth", Map.of("type", "apiKey", "in", "header", "name", "X-SDG-API-Key"),
                        "BearerAuth", Map.of("type", "http", "scheme", "bearer", "bearerFormat", "JWT or sdg_pat_*")
                ),
                "schemas", schemas
        ));

        Map<String, Object> problemRef = Map.of("content", Map.of(
                "application/problem+json", Map.of("schema", Map.of("$ref", "#/components/schemas/ProblemDetail"))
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
                "get", op("Projects", "List projects (cursor paginated)", List.of(cursorParam, limitParam),
                        Map.of("200", Map.of("description", "CursorPage of projects"))),
                "post", op("Projects", "Create a new project", List.of(),
                        Map.of("201", Map.of("description", "Created (Location header set)"),
                                "422", merge(problemRef, "Validation error")))
        ));
        paths.put("/api/v1/projects/{project}", Map.of(
                "get", op("Projects", "Get project summary", List.of(pathParam("project")),
                        Map.of("200", Map.of("description", "OK"), "404", merge(problemRef, "Not found"))),
                "patch", op("Projects", "Rename project", List.of(pathParam("project")),
                        Map.of("200", Map.of("description", "Renamed"), "422", merge(problemRef, "Validation error"))),
                "delete", op("Projects", "Delete project and associated runs/pools/webhooks", List.of(pathParam("project")),
                        Map.of("204", Map.of("description", "Deleted")))
        ));
        paths.put("/api/v1/projects/{project}/clone", Map.of(
                "post", op("Projects", "Clone project to a new name", List.of(pathParam("project")),
                        Map.of("201", Map.of("description", "Cloned"), "422", merge(problemRef, "Validation error")))
        ));
        paths.put("/api/v1/projects/{project}/config", Map.of(
                "get", op("Projects", "Get project config (returns ETag & X-SDG-Version)", List.of(pathParam("project")),
                        Map.of("200", Map.of("description", "OK"))),
                "put", op("Projects", "Save project config (supports If-Match optimistic locking)", List.of(pathParam("project")),
                        Map.of("200", Map.of("description", "Saved"), "409", merge(problemRef, "Version conflict")))
        ));
        paths.put("/api/v1/projects/{project}/schema", Map.of(
                "get", op("Projects", "Get resolved schema, tables, plan, and validation issues", List.of(pathParam("project")),
                        Map.of("200", Map.of("description", "OK")))
        ));
        paths.put("/api/v1/projects/{project}/revisions", Map.of(
                "get", op("Projects", "List config revision history", List.of(pathParam("project"), cursorParam, limitParam),
                        Map.of("200", Map.of("description", "CursorPage of revisions")))
        ));
        paths.put("/api/v1/projects/{project}/revisions/{revNo}/restore", Map.of(
                "post", op("Projects", "Restore a previous config revision", List.of(pathParam("project"), pathParam("revNo")),
                        Map.of("200", Map.of("description", "Restored")))
        ));
        paths.put("/api/v1/projects/{project}/runs", Map.of(
                "get", op("Runs", "List runs for a project", List.of(pathParam("project"), cursorParam, limitParam),
                        Map.of("200", Map.of("description", "CursorPage of runs"))),
                "post", op("Runs", "Start an asynchronous synthetic data generation run", List.of(pathParam("project"), idemParam),
                        Map.of("202", Map.of("description", "Accepted (Location & Retry-After headers set)"),
                                "409", merge(problemRef, "Idempotency-Key payload mismatch"),
                                "429", merge(problemRef, "Concurrency or rate limit exceeded")))
        ));
        paths.put("/api/v1/projects/{project}/copy-mask", Map.of(
                "post", op("Runs", "Start an asynchronous Copy & Mask migration run", List.of(pathParam("project"), idemParam),
                        Map.of("202", Map.of("description", "Accepted")))
        ));
        paths.put("/api/v1/runs", Map.of(
                "get", op("Runs", "List runs across accessible projects", List.of(cursorParam, limitParam),
                        Map.of("200", Map.of("description", "CursorPage of runs")))
        ));
        paths.put("/api/v1/runs/{runId}", Map.of(
                "get", op("Runs", "Get run status and telemetry", List.of(pathParam("runId")),
                        Map.of("200", Map.of("description", "OK"), "404", merge(problemRef, "Not found")))
        ));
        paths.put("/api/v1/runs/{runId}/cancel", Map.of(
                "post", op("Runs", "Request cooperative cancellation of a running job", List.of(pathParam("runId")),
                        Map.of("200", Map.of("description", "Cancellation recorded")))
        ));
        paths.put("/api/v1/runs/{runId}/rollback", Map.of(
                "post", op("Runs", "Surgically roll back rows inserted by a JDBC run using its PK manifest", List.of(pathParam("runId")),
                        Map.of("200", Map.of("description", "Rollback result")))
        ));
        paths.put("/api/v1/runs/{runId}/events", Map.of(
                "get", op("Runs", "Subscribe to Server-Sent Events (SSE) progress updates", List.of(pathParam("runId")),
                        Map.of("200", Map.of("description", "text/event-stream")))
        ));
        paths.put("/api/v1/runs/{runId}/attestation", Map.of(
                "get", op("Runs", "Download integrity-hashed PII compliance attestation (format=json|markdown|html)", List.of(pathParam("runId")),
                        Map.of("200", Map.of("description", "Attestation certificate")))
        ));
        paths.put("/api/v1/projects/{project}/profile/attestation", Map.of(
                "post", op("Projects", "Generate integrity-hashed attestation certificate for a zero-PII profile.json", List.of(pathParam("project")),
                        Map.of("200", Map.of("description", "Attestation certificate")))
        ));
        paths.put("/api/v1/projects/{project}/vend", Map.of(
                "post", op("Vending", "Vend a stateless synthetic mini-graph (JSON, SQL, or CSV)", List.of(pathParam("project"), idemParam),
                        Map.of("200", Map.of("description", "Vended payload")))
        ));
        paths.put("/api/v1/projects/{project}/scenarios", Map.of(
                "get", op("Vending", "List saved vending scenarios and pool depths", List.of(pathParam("project")),
                        Map.of("200", Map.of("description", "OK"))),
                "post", op("Vending", "Create a vending scenario", List.of(pathParam("project")),
                        Map.of("201", Map.of("description", "Created"), "422", merge(problemRef, "Validation error")))
        ));
        paths.put("/api/v1/projects/{project}/scenarios/{slug}", Map.of(
                "put", op("Vending", "Update a vending scenario", List.of(pathParam("project"), pathParam("slug")),
                        Map.of("200", Map.of("description", "Updated"))),
                "delete", op("Vending", "Delete a vending scenario", List.of(pathParam("project"), pathParam("slug")),
                        Map.of("204", Map.of("description", "Deleted")))
        ));
        paths.put("/api/v1/projects/{project}/scenarios/{slug}/refill", Map.of(
                "post", op("Vending", "Refill pre-warmed pool entries", List.of(pathParam("project"), pathParam("slug")),
                        Map.of("200", Map.of("description", "Refill result")))
        ));
        paths.put("/api/v1/projects/{project}/scenarios/{slug}/checkout", Map.of(
                "post", op("Vending", "Atomically check out an exclusive TTL-leased slice", List.of(pathParam("project"), pathParam("slug"), idemParam),
                        Map.of("200", Map.of("description", "Checked out"), "409", merge(problemRef, "Pool empty")))
        ));
        paths.put("/api/v1/projects/{project}/leases", Map.of(
                "get", op("Vending", "List pool items and leases (cursor paginated)", List.of(pathParam("project"), cursorParam, limitParam),
                        Map.of("200", Map.of("description", "CursorPage of leases")))
        ));
        paths.put("/api/v1/projects/{project}/leases/{leaseId}/renew", Map.of(
                "post", op("Vending", "Extend an active lease TTL", List.of(pathParam("project"), pathParam("leaseId")),
                        Map.of("200", Map.of("description", "Renewed")))
        ));
        paths.put("/api/v1/projects/{project}/leases/{leaseId}/release", Map.of(
                "post", op("Vending", "Release a lease (with optional surgical DB rollback)", List.of(pathParam("project"), pathParam("leaseId")),
                        Map.of("200", Map.of("description", "Released")))
        ));
        paths.put("/api/v1/projects/{project}/webhooks", Map.of(
                "get", op("Webhooks", "List registered webhooks (secrets masked)", List.of(pathParam("project")),
                        Map.of("200", Map.of("description", "OK"))),
                "post", op("Webhooks", "Register an outbound HMAC-SHA256 webhook (secret returned once)", List.of(pathParam("project")),
                        Map.of("201", Map.of("description", "Created"), "422", merge(problemRef, "Validation error")))
        ));
        paths.put("/api/v1/projects/{project}/webhooks/{webhookId}", Map.of(
                "delete", op("Webhooks", "Delete a webhook", List.of(pathParam("project"), pathParam("webhookId")),
                        Map.of("204", Map.of("description", "Deleted")))
        ));
        paths.put("/api/v1/projects/{project}/webhooks/{webhookId}/test", Map.of(
                "post", op("Webhooks", "Send a signed webhook.test ping", List.of(pathParam("project"), pathParam("webhookId")),
                        Map.of("200", Map.of("description", "Delivery outcome")))
        ));
        paths.put("/api/v1/secrets/providers", Map.of(
                "get", op("Security", "List enabled server-side secret reference providers (env:, file:, vault:, aws-sm:)", List.of(),
                        Map.of("200", Map.of(
                                "description", "Enabled secret providers (no secret values)",
                                "content", Map.of("application/json", Map.of("schema", Map.of("$ref", "#/components/schemas/SecretProvidersResponse")))
                        )))
        ));

        spec.put("paths", paths);
        return spec;
    }

    private static Map<String, Object> pathParam(String name) {
        return Map.of("name", name, "in", "path", "required", true, "schema", Map.of("type", "string"));
    }

    private static Map<String, Object> op(String tag, String summary, List<Map<String, Object>> params, Map<String, Object> responses) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tags", List.of(tag));
        m.put("summary", summary);
        if (!params.isEmpty()) m.put("parameters", params);
        m.put("responses", responses);
        return m;
    }

    private static Map<String, Object> merge(Map<String, Object> base, String description) {
        Map<String, Object> m = new LinkedHashMap<>(base);
        m.put("description", description);
        return m;
    }
}
