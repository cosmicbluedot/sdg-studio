package dev.sdg.server.api;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static dev.sdg.server.api.PlatformOpenApiSchemas.*;

/**
 * Package-private OpenAPI 3.1.0 component schemas for webhooks, profiler, join-sketches,
 * Sliced Wasserstein multivariate fidelity, workspace metadata, and Day-2 enterprise ops.
 */
final class PlatformOpenApiOpsSchemas {

    private PlatformOpenApiOpsSchemas() {}

    static void registerSchemas(Map<String, Object> s) {
        addWebhookAndProfileSchemas(s);
        addFidelityAndMetadataSchemas(s);
        addOpsSchemas(s);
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
        s.put("JoinSketchEstimate", obj(
                List.of("parentTable", "fkColumns", "distinctChildFkValues", "distinctParentPkValues",
                        "nullFkCount", "matchedChildRowRatio", "fanoutP50", "fanoutP95", "fanoutMax"),
                Map.of(
                        "parentTable", str(), "fkColumns", arrayOf(str()),
                        "distinctChildFkValues", integer(), "distinctParentPkValues", integer(),
                        "nullFkCount", integer(), "matchedChildRowRatio", num(),
                        "fanoutP50", num(), "fanoutP95", num(), "fanoutMax", num()
                )
        ));
        s.put("TableStatProfile", obj(List.of("table", "rowCount", "profiledRows", "columns"), Map.of(
                "table", str(), "rowCount", integer(), "profiledRows", integer(),
                "columns", arrayOf(objSchema()), "correlations", arrayOf(objSchema()),
                "nullGroups", arrayOf(objSchema()), "cardinalities", arrayOf(objSchema()),
                "categoricalDeps", arrayOf(objSchema()), "timeSeries", arrayOf(objSchema()),
                "joinSketches", arrayOf(ref("JoinSketchEstimate"))
        )));
        s.put("StatisticalProfileDocument", obj(List.of("schemaVersion", "generatedAt", "sourceKind", "tables"), Map.of(
                "schemaVersion", integer(), "generatedAt", str(), "sourceKind", str(), "dialect", nullableStr(),
                "privacy", obj(Map.of(
                        "differentialPrivacyEnabled", bool(), "epsilon", nullableNum(),
                        "kAnonymityThreshold", integer(), "maxEnumCardinality", integer(),
                        "maxSampleRowsPerTable", integer(), "suppressPiiHistograms", bool(), "seed", integer()
                )),
                "tables", arrayOf(ref("TableStatProfile")),
                "joinSketches", arrayOf(ref("JoinSketchEstimate")),
                "piiFindings", arrayOf(objSchema()), "notes", arrayOf(str())
        )));
        s.put("ComplianceAttestation", obj(
                List.of("attestationId", "kind", "projectName", "integrityAlgorithm", "integrityDigest"),
                Map.of(
                        "attestationId", str(), "kind", str(), "projectName", str(), "generatedAt", str(),
                        "integrityAlgorithm", str(), "integrityDigest", str(), "zeroPiiGuaranteed", bool()
                )
        ));
    }

    private static void addFidelityAndMetadataSchemas(Map<String, Object> s) {
        s.put("SlicedWassersteinFidelity", obj(
                List.of("table", "columns", "sampleCount", "referenceCount", "projectionCount",
                        "sw2Distance", "fidelityScorePct", "status"),
                Map.of(
                        "table", str(), "columns", arrayOf(str()),
                        "sampleCount", integer(), "referenceCount", integer(),
                        "projectionCount", integer(), "sw2Distance", num(),
                        "fidelityScorePct", num(),
                        "status", enumStr("PASS", "DRIFT", "LOW_SAMPLE", "SKIPPED")
                )
        ));
        s.put("FidelitySummary", obj(Map.of(
                "overallScorePct", nullableNum(),
                "columnCurves", arrayOf(objSchema()),
                "correlations", arrayOf(objSchema()),
                "categoricals", arrayOf(objSchema()),
                "seasonals", arrayOf(objSchema()),
                "rules", arrayOf(objSchema()),
                "multivariateFidelity", arrayOf(ref("SlicedWassersteinFidelity")),
                "diagnostics", arrayOf(str())
        )));
        s.put("QualityReport", obj(Map.ofEntries(
                prop("projectName", str()), prop("seed", integer()), prop("startedAt", str()),
                prop("durationMs", integer()), prop("totalRowsGenerated", integer()),
                prop("rowsPerSecond", num()), prop("allForeignKeysVerified", bool()),
                prop("tables", arrayOf(objSchema())), prop("assertions", arrayOf(objSchema())),
                prop("allAssertionsPassed", bool()),
                prop("statisticalFidelity", ref("FidelitySummary")),
                prop("chaosManifest", ref("ChaosManifest"))
        )));
        s.put("WorkspaceMetadataResponse", obj(
                List.of("dialects", "supportedSchemaImportFormats", "exportFormats", "warehouseTargets"),
                Map.ofEntries(
                        prop("dialects", arrayOf(str())),
                        prop("supportedSchemaImportFormats", arrayOf(enumStr(
                                "SQL_DDL", "DBT_MANIFEST", "FLYWAY_SQL", "LIQUIBASE_CHANGELOG"))),
                        prop("exportFormats", arrayOf(enumStr(
                                "JDBC", "SQL", "CSV", "JSON", "NDJSON", "PARQUET",
                                "DELTA", "CDC_DEBEZIUM", "DOCUMENT_NDJSON", "ELASTICSEARCH_BULK"))),
                        prop("pluginExportFormats", arrayOf(str())),
                        prop("warehouseTargets", arrayOf(enumStr("SNOWFLAKE", "BIGQUERY", "DATABRICKS", "REDSHIFT"))),
                        prop("generatorTypes", arrayOf(str())),
                        prop("tableModes", arrayOf(str())),
                        prop("allowProjectDelete", bool()),
                        prop("storageMode", str()),
                        prop("storageEngine", str()),
                        prop("authMode", str()),
                        prop("correlatedGroupTypes", arrayOf(str())),
                        prop("fakerPresets", arrayOf(str()))
                )
        ));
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
}
