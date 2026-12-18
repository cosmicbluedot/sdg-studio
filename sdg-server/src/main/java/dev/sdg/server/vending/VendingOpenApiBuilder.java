package dev.sdg.server.vending;

import dev.sdg.server.vending.VendingModels.VendingScenario;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds a lightweight OpenAPI 3.1.0 specification tailored to a single SDG Studio workspace
 * (including its saved vending scenario slugs) with zero external Swagger/Springdoc dependencies.
 */
public final class VendingOpenApiBuilder {

    private VendingOpenApiBuilder() {}

    public static Map<String, Object> buildSpec(String workspace, List<VendingScenario> scenarios) {
        List<String> slugs = scenarios.stream().map(VendingScenario::slug).toList();
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("openapi", "3.1.0");
        spec.put("info", Map.of(
                "title", "SDG Studio Test Data Vending API — " + workspace,
                "version", "1.0.0",
                "description", "On-demand synthetic mini-graph vending and atomic TTL-leased checkout pools for CI/CD and parallel QA suites."
        ));
        spec.put("security", List.of(Map.of("ApiKeyAuth", List.of()), Map.of("BearerAuth", List.of())));
        spec.put("components", Map.of(
                "securitySchemes", Map.of(
                        "ApiKeyAuth", Map.of("type", "apiKey", "in", "header", "name", "X-SDG-API-Key"),
                        "BearerAuth", Map.of("type", "http", "scheme", "bearer")
                )
        ));

        Map<String, Object> slugSchema = new LinkedHashMap<>();
        slugSchema.put("type", "string");
        if (!slugs.isEmpty()) slugSchema.put("enum", slugs);

        Map<String, Object> paths = new LinkedHashMap<>();
        String base = "/api/v1/vend/" + workspace;

        paths.put(base, Map.of("post", Map.of(
                "summary", "Vend a fresh stateless synthetic mini-graph",
                "parameters", List.of(Map.of("name", "Idempotency-Key", "in", "header", "required", false, "schema", Map.of("type", "string"))),
                "requestBody", Map.of("required", false, "content", Map.of("application/json", Map.of("example", Map.of(
                        "rowsPerTable", 1, "format", "JSON", "includeChildTables", true
                )))),
                "responses", Map.of("200", Map.of("description", "Generated referentially intact mini-graph"))
        )));
        paths.put(base + "/scenarios", Map.of(
                "get", Map.of("summary", "List saved vending scenarios and live pool counts", "responses", Map.of("200", Map.of("description", "OK"))),
                "post", Map.of("summary", "Create a saved vending scenario", "responses", Map.of("200", Map.of("description", "Created")))
        ));
        paths.put(base + "/scenarios/{slug}/checkout", Map.of("post", Map.of(
                "summary", "Atomically check out an exclusive TTL-leased slice (optionally seeded to a per-request targetJdbc)",
                "parameters", List.of(
                        Map.of("name", "slug", "in", "path", "required", true, "schema", slugSchema),
                        Map.of("name", "Idempotency-Key", "in", "header", "required", false, "schema", Map.of("type", "string"))
                ),
                "requestBody", Map.of("required", false, "content", Map.of("application/json", Map.of("example", Map.of(
                        "holder", "playwright-worker-1", "ttlSeconds", 900, "format", "JSON"
                )))),
                "responses", Map.of(
                        "200", Map.of("description", "Exclusive lease checked out"),
                        "409", Map.of("description", "Pool empty and auto-replenish disabled")
                )
        )));
        paths.put(base + "/scenarios/{slug}/refill", Map.of("post", Map.of(
                "summary", "Pre-warm / refill available pool items up to target size",
                "parameters", List.of(Map.of("name", "slug", "in", "path", "required", true, "schema", slugSchema)),
                "responses", Map.of("200", Map.of("description", "Refill result"))
        )));
        paths.put(base + "/leases", Map.of("get", Map.of(
                "summary", "List pool items and active/expired leases",
                "responses", Map.of("200", Map.of("description", "OK"))
        )));
        paths.put(base + "/leases/{leaseId}/renew", Map.of("post", Map.of(
                "summary", "Extend an active lease TTL",
                "parameters", List.of(Map.of("name", "leaseId", "in", "path", "required", true, "schema", Map.of("type", "string"))),
                "responses", Map.of("200", Map.of("description", "Renewed"))
        )));
        paths.put(base + "/leases/{leaseId}/release", Map.of("post", Map.of(
                "summary", "Release a lease (and run surgical rollback when targetJdbc is supplied for a DB-seeded lease)",
                "parameters", List.of(Map.of("name", "leaseId", "in", "path", "required", true, "schema", Map.of("type", "string"))),
                "responses", Map.of("200", Map.of("description", "Released"))
        )));
        spec.put("paths", paths);
        return spec;
    }
}
