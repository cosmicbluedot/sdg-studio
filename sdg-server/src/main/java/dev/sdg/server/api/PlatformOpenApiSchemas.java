package dev.sdg.server.api;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Package-private component schema definitions and OpenAPI 3.1 schema primitive builders
 * backing {@link PlatformOpenApiBuilder}.
 */
final class PlatformOpenApiSchemas {

    private PlatformOpenApiSchemas() {}

    static Map<String, Object> buildSchemas() {
        Map<String, Object> s = new LinkedHashMap<>();
        addCoreAndProjectSchemas(s);
        addConfigAndSchemaModels(s);
        addRunAndVendingSchemas(s);
        addWebhookAndProfileSchemas(s);
        return s;
    }

    private static void addCoreAndProjectSchemas(Map<String, Object> s) {
        s.put("ProblemDetail", describedObj("RFC 9457 error payload (application/problem+json)", Map.of(
                "type", Map.of("type", "string", "format", "uri"),
                "title", str(), "status", integer(), "detail", str(), "code", str(), "requestId", str(),
                "fieldErrors", arrayOf(obj(Map.of("field", str(), "message", str())))
        )));
        s.put("CursorPage", obj(Map.of(
                "data", arrayOf(objSchema()), "nextCursor", nullableStr(),
                "hasMore", bool(), "total", integer()
        )));
        s.put("SecretProvidersResponse", describedObj(
                "Enabled server-side named secret reference backends (zero secret values returned)",
                Map.of(
                        "envEnabled", bool(), "allowedEnvPrefixes", arrayOf(str()),
                        "fileEnabled", bool(), "filesBaseDir", str(),
                        "vaultEnabled", bool(), "awsSecretsEnabled", bool(), "examples", arrayOf(str())
                )
        ));
        s.put("ProjectSummary", obj(List.of("name", "dialect", "seed", "tableCount"), Map.of(
                "name", str(), "dialect", str(), "seed", integer(),
                "ddlFileCount", integer(), "tableCount", integer(),
                "dataSourceCount", integer(), "sample", bool(),
                "version", integer(), "myRole", str(), "myPermissions", arrayOf(str())
        )));
        s.put("CreateProjectRequest", obj(List.of("name"), Map.of(
                "name", str(), "dialect", str(), "seed", integer(), "defaultRows", integer()
        )));
        s.put("RenameProjectRequest", obj(List.of("name"), Map.of("name", str())));
        s.put("CloneProjectRequest", obj(List.of("targetName"), Map.of("targetName", str())));
        s.put("ConfigRevisionView", obj(
                List.of("revisionId", "projectName", "revNo", "contentHash", "createdAt"),
                Map.of(
                        "revisionId", str(), "projectName", str(), "revNo", integer(),
                        "contentHash", str(), "changeSummary", nullableStr(),
                        "createdBy", nullableStr(), "createdAt", str(), "configYaml", nullableStr()
                )
        ));
    }

    private static void addConfigAndSchemaModels(Map<String, Object> s) {
        s.put("ColumnRuleSpec", obj(Map.ofEntries(
                prop("template", str()), prop("type", str()), prop("nullRate", num()),
                prop("unique", bool()), prop("edgeCaseRate", num()), prop("mask", str()),
                prop("regex", str()), prop("start", integer()), prop("step", integer()),
                prop("format", str()), prop("minLength", integer()), prop("maxLength", integer()),
                prop("charset", str()),
                prop("values", arrayOf(obj(List.of("value"), Map.of("value", str(), "weight", integer())))),
                prop("min", num()), prop("max", num()), prop("scale", integer()),
                prop("distribution", str()), prop("mean", num()), prop("stdDev", num()),
                prop("median", num()), prop("p10", num()), prop("p90", num()),
                prop("alpha", num()), prop("beta", num()), prop("dispersion", num()), prop("zeroRate", num()),
                prop("quantiles", arrayOf(obj(List.of("p", "value"), Map.of("p", num(), "value", num())))),
                prop("whatIf", objSchema()), prop("seasonalPattern", objSchema()),
                prop("startDate", str()), prop("endDate", str()), prop("businessDaysOnly", bool()),
                prop("afterColumn", str()), prop("minDays", integer()), prop("maxDays", integer()),
                prop("asNumber", bool()), prop("payloadFormat", str()), prop("payloadTemplate", str()),
                prop("provider", str()), prop("expression", str()), prop("when", str()),
                prop("thenRule", ref("ColumnRuleSpec")),
                prop("cases", arrayOf(obj(Map.of("when", str(), "thenRule", ref("ColumnRuleSpec"))))),
                prop("elseRule", ref("ColumnRuleSpec")),
                prop("variants", arrayOf(obj(Map.of("label", str(), "weight", integer(), "rule", ref("ColumnRuleSpec"))))),
                prop("inputColumn", str()),
                prop("brackets", arrayOf(obj(Map.of("upTo", nullableNum(), "rate", num(), "flatFee", num())))),
                prop("constantValue", Map.of("description", "Constant literal value"))
        )));
        s.put("TableConfigSpec", obj(Map.ofEntries(
                prop("mode", enumStr("GENERATE", "SKIP", "EXISTING_DB", "SEED_FILE")),
                prop("rows", nullableInt()), prop("parentTable", nullableStr()),
                prop("minPerParent", nullableInt()), prop("maxPerParent", nullableInt()),
                prop("cardinalityDistribution", nullableStr()),
                prop("cardinalityMean", nullableNum()), prop("cardinalityDispersion", nullableNum()),
                prop("fkDistribution", str()), prop("seedFile", nullableStr()),
                prop("correlatedGroups", arrayOf(objSchema())), prop("scenarios", arrayOf(objSchema())),
                prop("filteredForeignKeys", arrayOf(objSchema())), prop("polymorphicForeignKeys", arrayOf(objSchema())),
                prop("rollups", arrayOf(objSchema())), prop("lookupGroups", arrayOf(objSchema())),
                prop("scd2", objSchema()), prop("parentCardinalityRules", arrayOf(objSchema())),
                prop("lifecycleChain", objSchema()), prop("siblingSplits", arrayOf(objSchema())),
                prop("exclusiveGroups", arrayOf(objSchema())), prop("logicalUniqueKeys", arrayOf(objSchema())),
                prop("rowInvariants", arrayOf(objSchema())), prop("selfRefHierarchy", objSchema()),
                prop("scopedForeignKeys", arrayOf(objSchema())), prop("stateMachine", objSchema()),
                prop("nonOverlappingRanges", arrayOf(objSchema())), prop("linkedColumns", arrayOf(objSchema())),
                prop("nullGroups", arrayOf(objSchema())), prop("timeSeriesDrifts", arrayOf(objSchema())),
                prop("categoricalDependencies", arrayOf(objSchema())),
                prop("stateAccumulators", arrayOf(objSchema())), prop("dagEdges", arrayOf(objSchema())),
                prop("columns", mapOf(ref("ColumnRuleSpec")))
        )));
        s.put("ProjectConfigDocument", obj(List.of("name", "dialect"), Map.ofEntries(
                prop("schemaVersion", str()),
                prop("name", str()), prop("dialect", str()), prop("locale", str()),
                prop("referenceDate", nullableStr()), prop("seed", integer()),
                prop("defaultRows", integer()), prop("edgeCaseRate", num()),
                prop("chunkCommitSize", integer()), prop("ddlFiles", arrayOf(str())),
                prop("dataSources", arrayOf(obj(Map.of(
                        "id", str(), "name", str(), "dialect", str(), "ddlFiles", arrayOf(str()),
                        "jdbcUrl", nullableStr(), "schemas", arrayOf(str()), "includeTables", arrayOf(str())
                )))),
                prop("projectTables", arrayOf(str())), prop("subsetTables", arrayOf(str())),
                prop("includeChildTables", bool()), prop("protectedHostPatterns", arrayOf(str())),
                prop("templates", mapOf(ref("ColumnRuleSpec"))), prop("templateColumnPatterns", mapOf(str())),
                prop("logicalForeignKeys", arrayOf(obj(Map.of(
                        "name", str(), "sourceTable", str(), "sourceColumns", arrayOf(str()),
                        "targetTable", str(), "targetColumns", arrayOf(str())
                )))),
                prop("assertions", arrayOf(objSchema())), prop("invariants", arrayOf(objSchema())),
                prop("holidayCalendar", objSchema()), prop("chaos", ref("ChaosConfig")),
                prop("masking", objSchema()), prop("tables", mapOf(ref("TableConfigSpec")))
        )));
        s.put("ColumnSchemaView", obj(
                List.of("name", "rawSqlType", "logicalType", "nullable", "identity", "computed", "temporal"),
                Map.ofEntries(
                        prop("name", str()), prop("rawSqlType", str()), prop("logicalType", str()),
                        prop("length", nullableInt()), prop("precision", nullableInt()), prop("scale", nullableInt()),
                        prop("nullable", bool()), prop("defaultExpression", nullableStr()),
                        prop("identity", bool()), prop("computed", bool()), prop("temporal", bool())
                )
        ));
        s.put("ForeignKeyView", obj(
                List.of("name", "sourceTable", "sourceColumns", "targetTable", "targetColumns", "logical"),
                Map.of(
                        "name", str(), "sourceTable", tableIdObj(), "sourceColumns", arrayOf(str()),
                        "targetTable", tableIdObj(), "targetColumns", arrayOf(str()), "logical", bool()
                )
        ));
        s.put("TableSchemaView", obj(List.of("id", "columns", "primaryKeyColumns", "foreignKeys"), Map.of(
                "id", tableIdObj(), "columns", arrayOf(ref("ColumnSchemaView")),
                "primaryKeyColumns", arrayOf(str()),
                "uniqueConstraints", arrayOf(obj(List.of("name", "columns", "primaryKey"), Map.of(
                        "name", str(), "columns", arrayOf(str()), "primaryKey", bool()
                ))),
                "foreignKeys", arrayOf(ref("ForeignKeyView")), "checkConstraints", arrayOf(objSchema())
        )));
        s.put("ValidationIssue", obj(List.of("severity", "code", "message"), Map.of(
                "severity", enumStr("ERROR", "WARNING"), "code", str(),
                "table", nullableStr(), "column", nullableStr(), "ruleType", nullableStr(),
                "message", str(), "precedenceNote", nullableStr(),
                "quickFix", obj(Map.of("action", str(), "label", str(), "description", nullableStr(), "params", objSchema()))
        )));
        s.put("ProjectSchemaResponse", obj(List.of("workspace", "dialect", "tables"), Map.of(
                "workspace", str(), "dialect", str(), "dataSources", arrayOf(objSchema()),
                "tables", arrayOf(ref("TableSchemaView")), "plan", objSchema(),
                "validationIssues", arrayOf(str()),
                "detailedValidationIssues", arrayOf(ref("ValidationIssue")), "diff", objSchema()
        )));
    }

    private static void addRunAndVendingSchemas(Map<String, Object> s) {
        s.put("ChaosConfig", obj(Map.ofEntries(
                prop("enabled", bool()),
                prop("rate", num()),
                prop("modes", arrayOf(enumStr(
                        "NULL_NON_NULLABLE", "NUMERIC_OUTLIER", "STRING_TRUNCATE_OVERFLOW",
                        "BAD_DATE_FORMAT", "DUPLICATE_ROW", "FK_ORPHAN"))),
                prop("targetTables", arrayOf(str())),
                prop("allowConstraintViolations", bool()),
                prop("maxInjections", nullableInt()),
                prop("seed", nullableInt())
        )));
        s.put("ChaosInjectionRecord", obj(
                List.of("table", "rowIndex", "column", "mode", "injectedValue"),
                Map.of(
                        "table", str(), "rowIndex", integer(), "column", str(),
                        "mode", str(), "originalValue", nullableStr(), "injectedValue", str()
                )
        ));
        s.put("ChaosManifest", obj(
                List.of("enabled", "configuredRate", "totalRowsObserved", "totalInjections",
                        "countsByMode", "countsByTable", "injections"),
                Map.of(
                        "enabled", bool(), "configuredRate", num(),
                        "totalRowsObserved", integer(), "totalInjections", integer(),
                        "countsByMode", mapOf(integer()), "countsByTable", mapOf(integer()),
                        "injections", arrayOf(ref("ChaosInjectionRecord"))
                )
        ));
        s.put("StartRunRequest", obj(Map.ofEntries(
                prop("formats", arrayOf(str())), prop("seedOverride", integer()),
                prop("jdbcUrl", str()), prop("username", str()), prop("password", str()),
                prop("loadMode", str()), prop("allowProdOverride", bool()),
                prop("subsetTables", arrayOf(str())), prop("includeChildTables", bool()),
                prop("bulkLoadMode", str()), prop("provisionMissingTables", bool()),
                prop("workers", Map.of("type", "integer", "minimum", 0)),
                prop("parquetCompression", enumStr("UNCOMPRESSED", "SNAPPY", "GZIP", "ZSTD")),
                prop("parquetLogicalTypes", bool()),
                prop("noManifest", bool()),
                prop("chaosConfig", ref("ChaosConfig")),
                prop("requireApproval", bool()),
                prop("approvalReason", str())
        )));
        s.put("CopyMaskPolicyReportRequest", obj(Map.of(
                "includedTables", arrayOf(str()),
                "masksByTable", mapOf(mapOf(str())),
                "exemptions", mapOf(mapOf(str()))
        )));
        s.put("PiiColumnFinding", obj(
                List.of("table", "column", "piiCategory", "exempted", "fkCoherenceDrift", "status"),
                Map.ofEntries(
                        prop("table", str()), prop("column", str()), prop("piiCategory", str()),
                        prop("detectedStrategy", nullableStr()), prop("configuredStrategy", nullableStr()),
                        prop("exempted", bool()), prop("exemptionReason", nullableStr()),
                        prop("fkCoherenceDrift", bool()), prop("fkCoherenceDetail", nullableStr()),
                        prop("status", enumStr(
                                "MASKED_FPE", "MASKED_HMAC", "MASKED_SYNTHETIC",
                                "EXEMPTED", "UNMASKED_BLOCKER", "FK_DRIFT_WARNING"))
                )
        ));
        s.put("PiiPolicyReport", obj(
                List.of("totalTablesEvaluated", "detectedPiiColumns", "maskedColumns",
                        "exemptedColumns", "unmaskedBlockers", "fkDriftWarnings",
                        "passed", "passedStrict", "findings"),
                Map.ofEntries(
                        prop("totalTablesEvaluated", integer()), prop("detectedPiiColumns", integer()),
                        prop("maskedColumns", integer()), prop("exemptedColumns", integer()),
                        prop("unmaskedBlockers", integer()), prop("fkDriftWarnings", integer()),
                        prop("passed", bool()), prop("passedStrict", bool()),
                        prop("findings", arrayOf(ref("PiiColumnFinding")))
                )
        ));
        s.put("CopyMaskStartRequest", obj(List.of("sourceJdbcUrl"), Map.ofEntries(
                prop("sourceDataSourceId", str()), prop("sourceJdbcUrl", str()),
                prop("sourceUsername", str()), prop("sourcePassword", str()),
                prop("targetJdbcUrl", str()), prop("targetUsername", str()), prop("targetPassword", str()),
                prop("formats", arrayOf(str())), prop("fkMode", str()), prop("seed", integer()),
                prop("executionMode", enumStr("AUTO", "TEMP_TABLE", "OUT_OF_CORE")),
                prop("resume", bool()), prop("resumeRunId", str()),
                prop("incrementalColumn", str()), prop("since", str()),
                prop("requireApproval", bool()), prop("approvalReason", str()),
                prop("queryTimeoutSeconds", integer())
        )));
        s.put("RunStatus", obj(List.of("runId", "workspace", "status", "startedAt", "rowsEmitted"), Map.ofEntries(
                prop("runId", str()), prop("workspace", str()), prop("triggeredBy", str()), prop("status", str()),
                prop("startedAt", str()), prop("finishedAt", nullableStr()), prop("formats", arrayOf(str())),
                prop("currentTable", nullableStr()), prop("rowsEmitted", integer()), prop("error", nullableStr()),
                prop("estimatedTargetRows", integer()), prop("completedTables", integer()), prop("totalTables", integer()),
                prop("qualityReport", objSchema()), prop("chaosManifest", ref("ChaosManifest")),
                prop("approvalRequired", bool()), prop("approvalReason", nullableStr()),
                prop("requestedByUserId", nullableStr()), prop("approvedBy", nullableStr()),
                prop("approvedAt", nullableStr()), prop("rejectionReason", nullableStr()),
                prop("artifactsExpired", bool())
        )));
        s.put("ParquetColumnSchema", obj(List.of("name", "type", "nullable"), Map.of(
                "name", str(), "type", str(), "nullable", bool()
        )));
        s.put("ParquetPreviewResponse", obj(
                List.of("runId", "file", "totalRows", "rowGroupCount", "codec", "schema", "rows"),
                Map.of(
                        "runId", str(), "file", str(), "totalRows", integer(),
                        "rowGroupCount", integer(), "codec", str(),
                        "schema", arrayOf(ref("ParquetColumnSchema")),
                        "rows", arrayOf(objSchema())
                )
        ));
        s.put("RollbackRequest", obj(Map.of(
                "jdbcUrl", str(), "username", str(), "password", str(), "chunkSize", integer()
        )));
        s.put("RollbackResult", obj(List.of("runId", "totalDeleted"), Map.of(
                "runId", str(), "totalDeleted", integer(), "deletedByTable", objSchema()
        )));
        s.put("VendRequest", obj(Map.of(
                "rowsPerTable", integer(), "seed", integer(),
                "subsetTables", arrayOf(str()), "includeChildTables", bool(), "format", str()
        )));
        s.put("VendResponse", obj(List.of("vendId", "workspace", "seed", "format", "qualityPassed"), Map.of(
                "vendId", str(), "workspace", str(), "seed", integer(), "durationMs", integer(),
                "format", str(), "qualityPassed", bool(), "truncated", bool(),
                "replayedFromIdempotencyKey", bool(), "rowCounts", objSchema(), "formattedText", nullableStr()
        )));
        s.put("CreateScenarioRequest", obj(List.of("displayName"), Map.of(
                "slug", str(), "displayName", str(), "description", nullableStr(),
                "subsetTables", arrayOf(str()), "includeChildren", bool(),
                "rowsPerTable", integer(), "outputFormat", str(),
                "defaultTtlSeconds", integer(), "poolTargetSize", integer(), "autoReplenish", bool()
        )));
        s.put("VendScenarioSummary", obj(List.of("scenario", "counts"), Map.of(
                "scenario", objSchema(),
                "counts", obj(Map.of(
                        "available", integer(), "checkedOut", integer(),
                        "consumed", integer(), "expiredPendingRollback", integer()
                ))
        )));
        s.put("VendRefillResponse", obj(List.of("scenarioSlug", "added"), Map.of(
                "scenarioSlug", str(), "added", integer(), "counts", objSchema()
        )));
        s.put("CheckoutRequest", obj(Map.of(
                "holder", str(), "ttlSeconds", integer(), "format", str(), "targetJdbc", objSchema()
        )));
        s.put("LeaseView", obj(List.of("leaseId", "scenarioSlug", "projectName", "status", "seed"), Map.of(
                "leaseId", str(), "scenarioId", str(), "scenarioSlug", str(), "projectName", str(),
                "status", str(), "seed", integer(), "holder", nullableStr(), "expiresAt", nullableStr()
        )));
        s.put("CheckoutResponse", obj(List.of("lease", "servedFromPool", "format", "qualityPassed"), Map.of(
                "lease", ref("LeaseView"), "replayedFromIdempotencyKey", bool(), "servedFromPool", bool(),
                "format", str(), "qualityPassed", bool(), "formattedText", nullableStr()
        )));
        s.put("ReleaseLeaseRequest", obj(Map.of(
                "burn", bool(), "skipRollback", bool(), "targetJdbc", objSchema()
        )));
        s.put("ReleaseResponse", obj(List.of("lease", "rolledBackRows", "message"), Map.of(
                "lease", ref("LeaseView"), "rolledBackRows", integer(), "message", str()
        )));
    }

    private static void addWebhookAndProfileSchemas(Map<String, Object> s) {
        s.put("WebhookView", obj(List.of("webhookId", "projectName", "targetUrl", "events", "enabled"), Map.of(
                "webhookId", str(), "projectName", str(), "targetUrl", str(), "signingSecret", str(),
                "events", arrayOf(str()), "enabled", bool(),
                "createdBy", str(), "createdAt", str(), "updatedAt", str()
        )));
        s.put("CreateWebhookRequest", obj(List.of("targetUrl", "events"), Map.of(
                "targetUrl", str(), "events", arrayOf(str()), "signingSecret", str(), "enabled", bool()
        )));
        s.put("WebhookTestResult", obj(List.of("webhookId", "deliveryId", "delivered", "statusCode", "durationMs"), Map.of(
                "webhookId", str(), "deliveryId", str(), "delivered", bool(),
                "statusCode", integer(), "durationMs", integer(), "error", nullableStr()
        )));
        s.put("WebhookDeliveryView", obj(
                List.of("deliveryId", "webhookId", "projectName", "eventType", "status",
                        "attempts", "maxAttempts", "createdAt", "updatedAt"),
                Map.ofEntries(
                        prop("deliveryId", str()), prop("webhookId", str()),
                        prop("projectName", str()), prop("eventType", str()),
                        prop("status", enumStr("PENDING", "RETRYING", "DELIVERED", "FAILED")),
                        prop("attempts", integer()), prop("maxAttempts", integer()),
                        prop("nextAttemptAt", nullableStr()), prop("lastStatusCode", nullableInt()),
                        prop("lastError", nullableStr()), prop("createdAt", str()), prop("updatedAt", str())
                )
        ));
        s.put("StatisticalProfileDocument", obj(List.of("schemaVersion", "generatedAt", "sourceKind", "tables"), Map.of(
                "schemaVersion", integer(), "generatedAt", str(), "sourceKind", str(), "dialect", nullableStr(),
                "privacy", obj(Map.of(
                        "differentialPrivacyEnabled", bool(), "epsilon", nullableNum(),
                        "kAnonymityThreshold", integer(), "maxEnumCardinality", integer(),
                        "maxSampleRowsPerTable", integer(), "suppressPiiHistograms", bool(), "seed", integer()
                )),
                "tables", arrayOf(objSchema()), "piiFindings", arrayOf(objSchema()), "notes", arrayOf(str())
        )));
        s.put("ComplianceAttestation", obj(
                List.of("attestationId", "kind", "projectName", "integrityAlgorithm", "integrityDigest"),
                Map.of(
                        "attestationId", str(), "kind", str(), "projectName", str(), "generatedAt", str(),
                        "integrityAlgorithm", str(), "integrityDigest", str(), "zeroPiiGuaranteed", bool()
                )
        ));
        addOpsSchemas(s);
    }

    private static void addOpsSchemas(Map<String, Object> s) {
        s.put("ApprovalPending", obj(List.of("runId", "workspace", "status", "startedAt"), Map.of(
                "runId", str(), "workspace", str(), "status", str(),
                "approvalReason", nullableStr(), "requestedByUserId", nullableStr(),
                "triggeredBy", nullableStr(), "startedAt", str(), "formats", arrayOf(str())
        )));
        s.put("ApproveRunRequest", obj(Map.of("comment", str())));
        s.put("RejectRunRequest", obj(Map.of("reason", str())));
        s.put("AuditVerificationResult", obj(List.of("valid", "entriesChecked"), Map.of(
                "valid", bool(), "entriesChecked", integer(), "checkpointsVerified", integer(),
                "latestSeqNo", nullableInt(), "latestEntryHash", nullableStr(),
                "firstBrokenSeqNo", nullableInt(), "message", nullableStr(), "verifiedAt", nullableStr()
        )));
        s.put("RetentionGcReport", obj(List.of("dryRun", "runsEvaluated", "runsPruned", "filesDeleted", "bytesReclaimed"), Map.of(
                "dryRun", bool(), "runsEvaluated", integer(), "runsPruned", integer(),
                "filesDeleted", integer(), "bytesReclaimed", integer(),
                "prunedRunIds", arrayOf(str()), "executedAt", nullableStr(), "notes", arrayOf(str())
        )));
        s.put("RetentionStatus", obj(List.of("enabled", "maxAgeDays", "maxRunsPerProject", "maxArtifactBytesPerProject", "dryRun", "cron"), Map.of(
                "enabled", bool(), "maxAgeDays", integer(), "maxRunsPerProject", integer(),
                "maxArtifactBytesPerProject", integer(), "dryRun", bool(), "cron", str(),
                "lastRunAt", nullableStr(), "lastReport", ref("RetentionGcReport")
        )));
        s.put("ConcurrencyQuotaStatus", obj(List.of("maxActiveRunsPerProject", "clusterActiveRuns", "maxClusterActiveRuns"), Map.of(
                "project", nullableStr(), "projectActiveRuns", nullableInt(),
                "maxActiveRunsPerProject", integer(), "clusterActiveRuns", integer(),
                "maxClusterActiveRuns", integer(), "projects", arrayOf(objSchema())
        )));
        s.put("KmsStatus", obj(List.of("provider"), Map.ofEntries(
                prop("provider", str()), prop("activeKeyId", nullableStr()),
                prop("signingAlgorithm", nullableStr()), prop("keyringEnabled", bool()),
                prop("activeSecretKid", nullableStr()), prop("totalKeys", integer()),
                prop("retiredVerifyKeys", integer()), prop("dynamicCredentialsEnabled", bool()),
                prop("vaultAddr", nullableStr()), prop("awsRegion", nullableStr())
        )));
    }

    static Map<String, Object> profileResponseSchema() {
        return obj(List.of("profile", "applyResult", "saved"), Map.of(
                "profile", ref("StatisticalProfileDocument"), "applyResult", objSchema(), "saved", bool()));
    }
    static Map<String, Object> jdbcProfileRequestSchema() {
        return obj(Map.of("connection", objSchema(), "privacy", objSchema(), "options", objSchema(),
                "configOverride", ref("ProjectConfigDocument"), "save", bool()));
    }
    static Map<String, Object> importProfileRequestSchema() {
        return obj(List.of("profile"), Map.of("profile", ref("StatisticalProfileDocument"),
                "options", objSchema(), "configOverride", ref("ProjectConfigDocument")));
    }
    static Map<String, Object> applyPiiRequestSchema() {
        return obj(Map.of("config", ref("ProjectConfigDocument"), "findings", arrayOf(objSchema()),
                "applyGenerationRules", bool(), "applyMaskingPolicy", bool(), "overwriteExisting", bool()));
    }
    static Map<String, Object> autoPiiResponseSchema() {
        return obj(List.of("config", "generationRulesAdded", "maskingRulesAdded", "details", "issues"), Map.of(
                "config", ref("ProjectConfigDocument"), "generationRulesAdded", integer(),
                "maskingRulesAdded", integer(), "details", arrayOf(str()), "issues", arrayOf(ref("ValidationIssue"))));
    }
    static Map<String, Object> previewCurveRequestSchema() {
        return obj(Map.of("rule", ref("ColumnRuleSpec"), "min", num(), "max", num(),
                "logicalType", str(), "buckets", integer(), "sampleCount", integer(), "seed", integer()));
    }
    static Map<String, Object> previewScatterRequestSchema() {
        return obj(Map.of("ruleX", ref("ColumnRuleSpec"), "minX", num(), "maxX", num(),
                "ruleY", ref("ColumnRuleSpec"), "minY", num(), "maxY", num(),
                "r", num(), "tailDegreesOfFreedom", nullableNum(), "count", integer(), "seed", integer()));
    }
    static Map<String, Object> fitSamplesResponseSchema() {
        return obj(List.of("recommendedDistribution", "explanation", "fitScorePct", "ksDistance", "suggestedRule"),
                Map.of("recommendedDistribution", str(), "explanation", str(), "fitScorePct", num(),
                        "ksDistance", num(), "suggestedRule", ref("ColumnRuleSpec")));
    }
    static Map<String, Object> repairMatrixResponseSchema() {
        return obj(List.of("wasModified", "maxDelta", "correlations"),
                Map.of("wasModified", bool(), "maxDelta", num(), "correlations", arrayOf(objSchema())));
    }
    static Map<String, Object> applyFixResponseSchema() {
        return obj(List.of("config", "issues"),
                Map.of("config", ref("ProjectConfigDocument"), "issues", arrayOf(ref("ValidationIssue"))));
    }
    static Map<String, Object> subsetEstimateRequestSchema() {
        return obj(List.of("sourceJdbcUrl", "subset"), Map.of(
                "sourceJdbcUrl", str(), "sourceUsername", str(), "sourcePassword", str(),
                "sourceDialect", str(), "sourceDataSourceId", str(), "seed", integer(),
                "subset", objSchema(), "configOverride", ref("ProjectConfigDocument")));
    }
    static Map<String, Object> fpePreviewRequestSchema() {
        return obj(List.of("strategy"), Map.of("strategy", str(), "fpeConfig", objSchema(),
                "samples", arrayOf(str()), "seed", integer(), "maskSecret", str()));
    }
    static Map<String, Object> previewResponseSchema() {
        return obj(List.of("table", "columns", "rows"),
                Map.of("table", str(), "columns", arrayOf(str()), "rows", arrayOf(objSchema())));
    }
    static Map<String, Object> driversResponseSchema() {
        return obj(List.of("dialects", "uploadedJars"),
                Map.of("dialects", arrayOf(objSchema()), "uploadedJars", arrayOf(str())));
    }

    private static Map<String, Object> tableIdObj() {
        return obj(List.of("name"), Map.of("dataSource", nullableStr(), "schema", nullableStr(), "name", str()));
    }
    private static Map<String, Object> describedObj(String desc, Map<String, Object> properties) {
        return Map.of("type", "object", "description", desc, "properties", properties);
    }
    static Map<String, Object> obj(Map<String, Object> properties) { return Map.of("type", "object", "properties", properties); }
    static Map<String, Object> obj(List<String> req, Map<String, Object> props) { return Map.of("type", "object", "required", req, "properties", props); }
    static Map.Entry<String, Object> prop(String name, Map<String, Object> schema) { return Map.entry(name, schema); }

    static Map<String, Object> str() { return Map.of("type", "string"); }
    static Map<String, Object> nullableStr() { return Map.of("type", List.of("string", "null")); }
    static Map<String, Object> enumStr(String... values) { return Map.of("type", "string", "enum", List.of(values)); }
    static Map<String, Object> integer() { return Map.of("type", "integer"); }
    static Map<String, Object> nullableInt() { return Map.of("type", List.of("integer", "null")); }
    static Map<String, Object> num() { return Map.of("type", "number"); }
    static Map<String, Object> nullableNum() { return Map.of("type", List.of("number", "null")); }
    static Map<String, Object> bool() { return Map.of("type", "boolean"); }
    static Map<String, Object> objSchema() { return Map.of("type", "object"); }
    static Map<String, Object> arrayOf(Map<String, Object> item) { return Map.of("type", "array", "items", item); }
    static Map<String, Object> mapOf(Map<String, Object> value) { return Map.of("type", "object", "additionalProperties", value); }
    static Map<String, Object> ref(String name) { return Map.of("$ref", "#/components/schemas/" + name); }
}
