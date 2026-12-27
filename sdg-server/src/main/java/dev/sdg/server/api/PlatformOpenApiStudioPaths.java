package dev.sdg.server.api;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static dev.sdg.server.api.PlatformOpenApiSchemas.*;

/**
 * OpenAPI 3.1.0 path and component schema registrations for SDG Studio's v0.3.0 capabilities:
 * live 25-row in-memory preview, SQL view-driven synthesis, live view introspection, and
 * target-schema DDL provisioning.
 */
final class PlatformOpenApiStudioPaths {

    static final String STUDIO_TAG = "Studio Preview, Views & Provisioning";
    static final String STUDIO_TAG_DESCRIPTION =
            "Bounded 25-row in-memory live preview, SQL view-driven constraint synthesis, and guarded target-schema DDL provisioning";

    private PlatformOpenApiStudioPaths() {}

    static void registerPaths(Map<String, Object> paths, Map<String, Object> problemRef) {
        List<Map<String, Object>> proj = List.of(pathParam("project"));
        String base = "/api/v1/projects/{project}";

        paths.put(base + "/preview/live", Map.of("post", operation(
                "Generate a bounded deterministic in-memory preview with rule highlights and invariant diagnostics",
                proj, jsonBody("PreviewRequest", false),
                Map.of("200", jsonResp("Bounded multi-table in-memory preview", ref("PreviewResult")),
                        "400", mergeProblem(problemRef, "Invalid focus table or preview request"))
        )));
        paths.put(base + "/preview/micro", Map.of("post", operation(
                "Execute a sub-50 ms single-table Before -> After micro-diff preview",
                proj, jsonBody("MicroPreviewRequest", true),
                Map.of("200", jsonResp("Single-table micro-diff preview", ref("MicroPreviewResult")),
                        "400", mergeProblem(problemRef, "Invalid focus table or micro-preview request"),
                        "422", mergeProblem(problemRef, "Validation error"))
        )));
        paths.put(base + "/runs/plan-shards", Map.of("post", operation(
                "Compute dry-run horizontal shard allocations and Helm shardedJob values",
                proj, jsonBody("PlanShardsRequest", false),
                Map.of("200", jsonResp("Horizontal shard allocation plan", ref("ShardPlanResponse")),
                        "400", mergeProblem(problemRef, "Invalid shard planning configuration"),
                        "422", mergeProblem(problemRef, "Validation error"))
        )));
        paths.put(base + "/rules/compile", Map.of("post", operation(
                "Compile a natural-language rule prompt into a schema-grounded YAML patch and validated draft config",
                proj, jsonBody("CompileRuleRequest", true),
                Map.of("200", jsonResp("Compiled rule patch and validation diagnostics", ref("CompileRuleResponse")),
                        "400", mergeProblem(problemRef, "Invalid rule compilation request"),
                        "403", mergeProblem(problemRef, "Requires PROJECT_READ or blocked by external assist SSRF guard"),
                        "422", mergeProblem(problemRef, "Validation error"))
        )));
        paths.put(base + "/views/analyze", Map.of("post", operation(
                "Analyze a read-only SQL view or SELECT query, compile synthesis rules, and simulate projected view rows",
                proj, jsonBody("ViewAnalyzeRequest", true),
                Map.of("200", jsonResp("Compiled view synthesis plan and preview rows", ref("ViewAnalyzeResponse")),
                        "400", mergeProblem(problemRef, "Invalid or non-read-only SQL statement"),
                        "422", mergeProblem(problemRef, "Validation error"))
        )));
        paths.put(base + "/views/introspect-live", Map.of("post", operation(
                "List read-only database views and their SQL definitions from a validated live JDBC connection",
                proj, jsonBody("LiveViewsIntrospectRequest", true),
                Map.of("200", jsonResp("Discovered database views", ref("LiveViewsIntrospectResponse")),
                        "403", mergeProblem(problemRef, "RBAC or JDBC SSRF guardrail rejection"),
                        "422", mergeProblem(problemRef, "Validation error"))
        )));
        paths.put(base + "/target-schema/plan", Map.of("post", operation(
                "Inspect a target database (read-only) and build a deterministic DDL provisioning plan",
                proj, jsonBody("TargetSchemaPlanRequest", true),
                Map.of("200", jsonResp("Read-only target-schema provisioning plan", ref("ProvisionPlan")),
                        "403", mergeProblem(problemRef, "Requires RUN_EXECUTE or blocked by JDBC SSRF guard"),
                        "422", mergeProblem(problemRef, "Validation error"))
        )));
        paths.put(base + "/target-schema/apply", Map.of("post", operation(
                "Apply CREATE_MISSING (RUNNER+) or guarded CLEAN_RECREATE (EDITOR+) DDL statements against a target database",
                proj, jsonBody("TargetSchemaApplyRequest", true),
                Map.of("200", jsonResp("Target-schema provisioning execution summary", ref("ProvisionResult")),
                        "400", mergeProblem(problemRef, "Missing destructive confirmation or mismatched target token"),
                        "403", mergeProblem(problemRef, "Insufficient RBAC permission or protected host/SSRF guard"),
                        "422", mergeProblem(problemRef, "Validation error"))
        )));
        paths.put(base + "/warehouse-ddl", Map.of("post", operation(
                "Generate deterministic Snowflake, BigQuery, Databricks Delta, or Redshift DDL and load statements",
                proj, jsonBody("WarehouseDdlRequest", true),
                Map.of("200", jsonResp("Generated warehouse DDL and bulk-load script bundle", ref("WarehouseDdlResponse")),
                        "400", mergeProblem(problemRef, "Invalid warehouse target or empty schema"),
                        "403", mergeProblem(problemRef, "Requires PROJECT_READ permission"),
                        "422", mergeProblem(problemRef, "Validation error"))
        )));
        Map<String, Object> listPacksOp = new LinkedHashMap<>();
        listPacksOp.put("tags", List.of("Projects"));
        listPacksOp.put("summary", "List built-in composable domain YAML packs");
        listPacksOp.put("responses", Map.of("200", jsonResp("Built-in domain pack catalog", ref("PackCatalogResponse"))));
        paths.put("/api/v1/packs", Map.of("get", listPacksOp));
        paths.put(base + "/packs/apply", Map.of("post", operation(
                "Non-destructively apply a built-in domain YAML pack onto a project configuration",
                proj, jsonBody("ApplyPackRequest", true),
                Map.of("200", jsonResp("Applied domain pack summary and updated configuration", ref("ApplyPackResponse")),
                        "400", mergeProblem(problemRef, "Unknown domain pack identifier"),
                        "403", mergeProblem(problemRef, "Requires PROJECT_EDIT permission"),
                        "422", mergeProblem(problemRef, "Validation error"))
        )));
    }

    static void registerSchemas(Map<String, Object> s) {
        s.put("PreviewRequest", obj(Map.of(
                "draftConfig", ref("ProjectConfigDocument"), "focusTable", nullableStr(),
                "seed", nullableInt(), "rows", nullableInt(),
                "subsetTables", arrayOf(str()), "includeChildTables", bool()
        )));
        s.put("PreviewResult", obj(
                List.of("seed", "durationMs", "timedOut", "warnings", "tables",
                        "assertions", "totalInvariantsChecked", "totalInvariantViolations"),
                Map.ofEntries(
                        prop("seed", integer()), prop("durationMs", integer()), prop("timedOut", bool()),
                        prop("warnings", arrayOf(str())),
                        prop("tables", arrayOf(obj(
                                List.of("table", "mode", "columns", "columnHighlights", "rows", "totalGenerated", "truncated"),
                                Map.of("table", str(), "mode", str(), "columns", arrayOf(str()),
                                        "columnHighlights", arrayOf(obj(Map.of(
                                                "column", str(), "generatorType", str(), "foreignKey", bool(),
                                                "primaryKey", bool(), "hasMask", bool(), "hasCheckConstraint", bool()))),
                                        "rows", arrayOf(objSchema()), "totalGenerated", integer(), "truncated", bool())
                        ))),
                        prop("assertions", arrayOf(obj(Map.of(
                                "name", str(), "table", nullableStr(), "column", nullableStr(),
                                "passed", bool(), "detail", nullableStr())))),
                        prop("totalInvariantsChecked", integer()), prop("totalInvariantViolations", integer()),
                        prop("violations", arrayOf(ref("PreviewViolation")))
                )
        ));
        s.put("PreviewViolation", obj(
                List.of("table", "rowIndex", "ruleId", "ruleKind", "message"),
                Map.of(
                        "table", str(), "rowIndex", integer(), "column", nullableStr(),
                        "ruleId", str(), "ruleKind", str(), "message", str(),
                        "fkParentTable", nullableStr(), "fkParentRowIndex", nullableInt()
                )
        ));
        s.put("MicroPreviewRequest", obj(List.of("focusTable"), Map.of(
                "focusTable", str(), "tableConfigOverride", objSchema(),
                "includeSavedBaseline", bool(), "draftConfig", ref("ProjectConfigDocument"),
                "seed", nullableInt(), "rows", nullableInt()
        )));
        s.put("MicroPreviewResult", obj(
                List.of("focusTable", "seed", "durationMs", "columns", "columnHighlights",
                        "beforeRows", "afterRows", "changedColumns", "violations", "assertions", "warnings"),
                Map.ofEntries(
                        prop("focusTable", str()), prop("seed", integer()), prop("durationMs", integer()),
                        prop("columns", arrayOf(str())), prop("columnHighlights", arrayOf(objSchema())),
                        prop("beforeRows", arrayOf(objSchema())), prop("afterRows", arrayOf(objSchema())),
                        prop("changedColumns", arrayOf(str())), prop("violations", arrayOf(ref("PreviewViolation"))),
                        prop("assertions", arrayOf(objSchema())), prop("warnings", arrayOf(str()))
                )
        ));
        s.put("PlanShardsRequest", obj(Map.of(
                "mode", enumStr("COMPONENT", "FACT_RANGE", "ROOT_RANGE"),
                "shardCount", Map.of("type", "integer", "minimum", 1, "maximum", 256), "rootTable", nullableStr(),
                "phase", enumStr("ALL", "REPLICATED", "SHARDED"),
                "referenceDate", nullableStr(), "draftConfig", ref("ProjectConfigDocument")
        )));
        s.put("ShardAllocation", obj(
                List.of("shardIndex", "tableCount", "estimatedRows", "weightPct", "assignedTables"),
                Map.of(
                        "shardIndex", integer(), "tableCount", integer(), "estimatedRows", integer(),
                        "weightPct", obj(Map.of("type", "number")), "assignedTables", arrayOf(str())
                )
        ));
        s.put("ShardPlanResponse", obj(
                List.of("mode", "shardCount", "phase", "totalEstimatedRows", "skewRatio", "shards", "helmValuesYaml", "warnings"),
                Map.ofEntries(
                        prop("mode", str()), prop("shardCount", integer()), prop("phase", str()),
                        prop("rootTable", nullableStr()), prop("totalEstimatedRows", integer()),
                        prop("skewRatio", obj(Map.of("type", "number"))),
                        prop("shards", arrayOf(ref("ShardAllocation"))),
                        prop("helmValuesYaml", str()), prop("warnings", arrayOf(str()))
                )
        ));
        s.put("CompileRuleRequest", obj(List.of("prompt"), Map.of(
                "prompt", str(),
                "tableHint", nullableStr(),
                "draftConfig", ref("ProjectConfigDocument")
        )));
        s.put("CompileRuleResponse", obj(
                List.of("matched", "summary", "ruleKind", "targetColumns", "candidateConfig",
                        "candidateYaml", "patchYaml", "issues", "confidence", "warnings"),
                Map.ofEntries(
                        prop("matched", bool()),
                        prop("summary", str()),
                        prop("ruleKind", str()),
                        prop("targetTable", nullableStr()),
                        prop("targetColumns", arrayOf(str())),
                        prop("candidateConfig", ref("ProjectConfigDocument")),
                        prop("candidateYaml", str()),
                        prop("patchYaml", str()),
                        prop("issues", arrayOf(ref("ValidationIssue"))),
                        prop("confidence", obj(Map.of("type", "number"))),
                        prop("warnings", arrayOf(str()))
                )
        ));
        s.put("ViewAnalyzeRequest", obj(List.of("viewSql"), Map.of(
                "viewSql", str(), "draftConfig", ref("ProjectConfigDocument"),
                "applyMode", enumStr("MERGE_PROJECT_RULES", "SAVE_SCENARIO"),
                "scenarioName", nullableStr(), "scenarioCount", nullableInt(),
                "previewRows", nullableInt(), "seed", nullableInt()
        )));
        s.put("ViewAnalyzeResponse", obj(
                List.of("viewName", "applyMode", "baseTables", "requiredParentTables", "unmappedTables",
                        "joins", "projections", "predicates", "groupByColumns", "warnings",
                        "validationIssues", "appliedRuleSummaries", "compiledConfig",
                        "previewColumns", "previewViewRows", "matchedRows", "evaluatedRows", "previewBaseTableRows"),
                Map.ofEntries(
                        prop("viewName", str()), prop("applyMode", enumStr("MERGE_PROJECT_RULES", "SAVE_SCENARIO")),
                        prop("baseTables", arrayOf(str())), prop("requiredParentTables", arrayOf(str())),
                        prop("unmappedTables", arrayOf(str())),
                        prop("joins", arrayOf(obj(Map.of(
                                "leftTable", nullableStr(), "leftColumn", nullableStr(),
                                "rightTable", nullableStr(), "rightColumn", nullableStr(),
                                "kind", str(), "rawCondition", str())))),
                        prop("projections", arrayOf(obj(Map.of(
                                "outputAlias", str(), "sourceTable", nullableStr(),
                                "sourceColumn", nullableStr(), "rawExpression", str())))),
                        prop("predicates", arrayOf(obj(Map.of(
                                "rawSql", str(), "targetTable", nullableStr(), "targetColumn", nullableStr(),
                                "operator", str(), "literalValues", arrayOf(str()),
                                "rhsTable", nullableStr(), "rhsColumn", nullableStr(),
                                "status", enumStr("ENFORCED", "APPROXIMATED", "UNSUPPORTED_MANUAL"),
                                "compiledRuleSummary", str())))),
                        prop("groupByColumns", arrayOf(str())), prop("warnings", arrayOf(str())),
                        prop("validationIssues", arrayOf(str())), prop("appliedRuleSummaries", arrayOf(str())),
                        prop("compiledConfig", ref("ProjectConfigDocument")),
                        prop("previewColumns", arrayOf(str())), prop("previewViewRows", arrayOf(objSchema())),
                        prop("matchedRows", integer()), prop("evaluatedRows", integer()),
                        prop("previewBaseTableRows", mapOf(arrayOf(objSchema())))
                )
        ));
        s.put("LiveViewsIntrospectRequest", obj(List.of("jdbcUrl"), Map.of(
                "jdbcUrl", str(), "username", nullableStr(), "password", nullableStr(),
                "passwordRef", nullableStr(), "schemaFilter", nullableStr(), "dialect", nullableStr()
        )));
        s.put("LiveViewsIntrospectResponse", obj(List.of("views", "warnings"), Map.of(
                "views", arrayOf(obj(List.of("name", "qualifiedName"), Map.of(
                        "schema", nullableStr(), "name", str(),
                        "qualifiedName", str(), "definitionSql", nullableStr()))),
                "warnings", arrayOf(str())
        )));
        s.put("TargetSchemaPlanRequest", obj(List.of("jdbcUrl"), Map.ofEntries(
                prop("jdbcUrl", str()), prop("username", nullableStr()), prop("password", nullableStr()),
                prop("passwordRef", nullableStr()), prop("dialect", nullableStr()), prop("dataSourceId", nullableStr()),
                prop("subsetTables", arrayOf(str())), prop("includeChildTables", bool()),
                prop("mode", enumStr("CREATE_MISSING", "CLEAN_RECREATE")),
                prop("deferForeignKeys", bool()), prop("includeCheckConstraints", bool()), prop("allowProtectedHost", bool())
        )));
        s.put("TargetSchemaApplyRequest", obj(List.of("jdbcUrl"), Map.ofEntries(
                prop("jdbcUrl", str()), prop("username", nullableStr()), prop("password", nullableStr()),
                prop("passwordRef", nullableStr()), prop("dialect", nullableStr()), prop("dataSourceId", nullableStr()),
                prop("subsetTables", arrayOf(str())), prop("includeChildTables", bool()),
                prop("mode", enumStr("CREATE_MISSING", "CLEAN_RECREATE")),
                prop("deferForeignKeys", bool()), prop("includeCheckConstraints", bool()),
                prop("allowProtectedHost", bool()), prop("confirmDestructiveRecreate", bool()),
                prop("confirmTargetToken", nullableStr()), prop("applyForeignKeysNow", bool())
        )));
        s.put("ProvisionPlan", obj(
                List.of("dialect", "mode", "destructive", "deferForeignKeys", "targetDatabaseToken",
                        "tables", "dropStatements", "schemaStatements", "createTableStatements",
                        "foreignKeyStatements", "warnings"),
                Map.ofEntries(
                        prop("dialect", str()), prop("mode", enumStr("CREATE_MISSING", "CLEAN_RECREATE")),
                        prop("destructive", bool()), prop("deferForeignKeys", bool()),
                        prop("targetDatabaseToken", str()),
                        prop("tables", arrayOf(obj(List.of("table", "status", "warnings", "ddlStatements"), Map.of(
                                "table", str(),
                                "status", enumStr("MISSING", "EXISTS_COMPATIBLE", "EXISTS_WITH_DRIFT", "WILL_RECREATE"),
                                "warnings", arrayOf(str()), "ddlStatements", arrayOf(str()))))),
                        prop("dropStatements", arrayOf(str())), prop("schemaStatements", arrayOf(str())),
                        prop("createTableStatements", arrayOf(str())), prop("foreignKeyStatements", arrayOf(str())),
                        prop("warnings", arrayOf(str()))
                )
        ));
        s.put("ProvisionResult", obj(
                List.of("dialect", "mode", "schemasCreated", "tablesDropped", "tablesCreated",
                        "foreignKeysAdded", "tablesSkippedExisting", "executedStatements", "warnings", "durationMs"),
                Map.of("dialect", str(), "mode", enumStr("CREATE_MISSING", "CLEAN_RECREATE"),
                        "schemasCreated", integer(), "tablesDropped", integer(), "tablesCreated", integer(),
                        "foreignKeysAdded", integer(), "tablesSkippedExisting", integer(),
                        "executedStatements", arrayOf(str()), "warnings", arrayOf(str()), "durationMs", integer())
        ));
        s.put("PackSummary", obj(
                List.of("id", "slug", "name", "domain", "description", "highlights", "tables", "holidayPresets", "ruleCount"),
                Map.of(
                        "id", str(), "slug", str(), "name", str(), "domain", str(),
                        "description", str(), "highlights", arrayOf(str()),
                        "tables", arrayOf(str()), "holidayPresets", arrayOf(str()),
                        "ruleCount", integer()
                )
        ));
        s.put("PackCatalogResponse", obj(
                List.of("packs"),
                Map.of("packs", arrayOf(ref("PackSummary")))
        ));
        s.put("ApplyPackRequest", obj(
                List.of("packId"),
                Map.of(
                        "packId", str(), "overwriteExisting", bool(), "save", bool(),
                        "expectedVersion", nullableInt(), "draftConfig", ref("ProjectConfigDocument")
                )
        ));
        s.put("ApplyPackResponse", obj(
                List.of("packId", "packName", "tablesUpdated", "rulesAdded", "rulesOverwritten",
                        "appliedSummaries", "saved", "config", "issues"),
                Map.of(
                        "packId", str(), "packName", str(),
                        "tablesUpdated", integer(), "rulesAdded", integer(), "rulesOverwritten", integer(),
                        "appliedSummaries", arrayOf(str()), "saved", bool(), "version", nullableInt(),
                        "config", ref("ProjectConfigDocument"), "issues", arrayOf(ref("ValidationIssue"))
                )
        ));
        s.put("WarehouseDdlRequest", obj(List.of("target"), Map.ofEntries(
                prop("target", enumStr("SNOWFLAKE", "BIGQUERY", "DATABRICKS", "REDSHIFT")),
                prop("catalog", nullableStr()), prop("schema", nullableStr()),
                prop("stage", nullableStr()), prop("uriPrefix", nullableStr()),
                prop("iamRole", nullableStr()), prop("copyIntoForDatabricks", bool()),
                prop("dataSourceId", nullableStr()),
                prop("subsetTables", arrayOf(str())), prop("includeChildTables", bool())
        )));
        s.put("WarehouseDdlResponse", obj(
                List.of("target", "fileName", "sqlScript", "statementsByTable", "tableCount"),
                Map.of(
                        "target", enumStr("SNOWFLAKE", "BIGQUERY", "DATABRICKS", "REDSHIFT"),
                        "fileName", str(), "sqlScript", str(),
                        "statementsByTable", mapOf(str()), "tableCount", integer()
                )
        ));
    }

    private static Map<String, Object> pathParam(String name) {
        return Map.of("name", name, "in", "path", "required", true, "schema", str());
    }

    private static Map<String, Object> jsonBody(String schemaName, boolean required) {
        return Map.of("required", required, "content", Map.of("application/json", Map.of("schema", ref(schemaName))));
    }

    private static Map<String, Object> jsonResp(String desc, Map<String, Object> schema) {
        return Map.of("description", desc, "content", Map.of("application/json", Map.of("schema", schema)));
    }

    private static Map<String, Object> operation(
            String summary, List<Map<String, Object>> params,
            Map<String, Object> requestBody, Map<String, Object> responses
    ) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tags", List.of(STUDIO_TAG));
        m.put("summary", summary);
        m.put("parameters", params);
        m.put("requestBody", requestBody);
        m.put("responses", responses);
        return m;
    }

    private static Map<String, Object> mergeProblem(Map<String, Object> base, String description) {
        Map<String, Object> m = new LinkedHashMap<>(base);
        m.put("description", description);
        return m;
    }
}
