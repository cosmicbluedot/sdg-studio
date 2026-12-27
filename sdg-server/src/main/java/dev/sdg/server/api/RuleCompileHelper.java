package dev.sdg.server.api;

import dev.sdg.core.compiler.RuleNlCompiler;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.config.ValidationIssue;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.security.JdbcSecurityValidator;
import dev.sdg.server.SdgProperties;
import dev.sdg.server.api.StudioFeaturesDtos.CompileRuleRequest;
import dev.sdg.server.api.StudioFeaturesDtos.CompileRuleResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Package-private collaborator for {@link StudioFeaturesService#compileRule}, wrapping the
 * deterministic {@link RuleNlCompiler} with optional SSRF-guarded external LLM assist when
 * {@code SDG_RULE_COMPILER_ENDPOINT} is configured.
 */
final class RuleCompileHelper {

    private static final Logger log = LoggerFactory.getLogger(RuleCompileHelper.class);
    private static final int MAX_ASSIST_RESPONSE_BYTES = 65_536;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    private static final Pattern SPEL_TYPE_EXPR = Pattern.compile("(?i)\\bT\\s*\\(");
    private static final Set<String> FORBIDDEN_PATCH_KEYS = Set.of(
            "datasources", "masking", "ddlfiles", "subset", "protectedhostpatterns"
    );

    private final RuleNlCompiler compiler = new RuleNlCompiler();
    private final ProjectConfigLoader configLoader = new ProjectConfigLoader();
    private final JsonMapper jsonMapper = JsonMapper.builder().build();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    CompileRuleResponse compile(
            SchemaModel schema,
            ProjectConfig effectiveConfig,
            CompileRuleRequest req,
            SdgProperties props,
            String endpointOverride
    ) {
        RuleNlCompiler.CompileRuleResult det = compiler.compile(
                schema, effectiveConfig, req.prompt(), req.tableHint());
        if (det.matched()) {
            return toResponse(det);
        }

        String endpoint = (endpointOverride != null && !endpointOverride.isBlank())
                ? endpointOverride.trim()
                : trimToNull(System.getenv("SDG_RULE_COMPILER_ENDPOINT"));
        if (endpoint == null) {
            return toResponse(det);
        }

        URI uri = validateEndpointUri(endpoint, props.isPrivateJdbcHostsAllowed());
        try {
            CompileRuleResponse assisted = requestLlmAssist(uri, schema, effectiveConfig, req);
            if (assisted != null) {
                return assisted;
            }
        } catch (SecurityException se) {
            throw se;
        } catch (Exception ex) {
            log.warn("Optional rule compiler assist failed: {}", JdbcSecurityValidator.sanitizeErrorMessage(ex.getMessage()));
            List<String> warnings = new ArrayList<>(det.warnings());
            warnings.add("External rule compiler assist unavailable; using deterministic diagnostics.");
            return new CompileRuleResponse(
                    det.matched(), det.summary(), det.ruleKind(), det.targetTable(),
                    det.targetColumns(), det.candidateConfig(),
                    configLoader.toYaml(det.candidateConfig()), det.patchYaml(),
                    det.issues(), det.confidence(), warnings);
        }
        return toResponse(det);
    }

    static URI validateEndpointUri(String rawUrl, boolean allowPrivateHosts) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new SecurityException("Rule compiler endpoint must not be blank");
        }
        URI uri;
        try {
            uri = URI.create(rawUrl.trim());
        } catch (IllegalArgumentException ex) {
            throw new SecurityException("Invalid rule compiler endpoint URI");
        }
        String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
        boolean schemeOk = "https".equals(scheme) || ("http".equals(scheme) && allowPrivateHosts);
        if (!schemeOk) {
            throw new SecurityException("Rule compiler endpoint must use https (or http only when private hosts are allowed)");
        }
        if (uri.getUserInfo() != null) {
            throw new SecurityException("Rule compiler endpoint must not embed userinfo credentials");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new SecurityException("Rule compiler endpoint must include a hostname");
        }
        JdbcSecurityValidator.validateHost(host, allowPrivateHosts);
        return uri;
    }

    private CompileRuleResponse requestLlmAssist(
            URI uri,
            SchemaModel schema,
            ProjectConfig effectiveConfig,
            CompileRuleRequest req
    ) throws IOException, InterruptedException {
        Map<String, Object> schemaSummary = new LinkedHashMap<>();
        List<Map<String, Object>> tables = new ArrayList<>();
        for (TableDef t : schema.allTables()) {
            tables.add(Map.of(
                    "table", t.id().qualifiedName(),
                    "columns", t.columns().stream().map(c -> c.name() + ":" + c.logicalType()).toList()
            ));
        }
        schemaSummary.put("prompt", req.prompt());
        if (req.tableHint() != null) schemaSummary.put("tableHint", req.tableHint());
        schemaSummary.put("tables", tables);

        HttpRequest httpReq = HttpRequest.newBuilder(uri)
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonMapper.writeValueAsString(schemaSummary), StandardCharsets.UTF_8))
                .build();

        HttpResponse<InputStream> resp = httpClient.send(httpReq, HttpResponse.BodyHandlers.ofInputStream());
        byte[] raw;
        try (InputStream body = resp.body()) {
            raw = body.readNBytes(MAX_ASSIST_RESPONSE_BYTES + 1);
        }
        if (raw.length > MAX_ASSIST_RESPONSE_BYTES) {
            throw new IOException("Rule compiler assist response exceeded 64 KB limit");
        }
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("Rule compiler assist returned HTTP " + resp.statusCode());
        }

        JsonNode root = jsonMapper.readTree(new String(raw, StandardCharsets.UTF_8));
        String patchYaml = root.path("patchYaml").asString("");
        if (patchYaml.isBlank()) {
            return null;
        }
        return applyAndValidateAssistPatch(schema, effectiveConfig, root, patchYaml);
    }

    CompileRuleResponse applyAndValidateAssistPatch(
            SchemaModel schema,
            ProjectConfig effectiveConfig,
            JsonNode meta,
            String patchYaml
    ) {
        if (SPEL_TYPE_EXPR.matcher(patchYaml).find()) {
            throw new SecurityException("Rule compiler patch rejected: forbidden SpEL type expression T(...)");
        }
        String lower = patchYaml.toLowerCase(Locale.ROOT);
        for (String key : FORBIDDEN_PATCH_KEYS) {
            if (lower.contains(key + ":")) {
                throw new SecurityException("Rule compiler patch may not mutate '" + key + "'");
            }
        }
        ProjectConfig parsedPatch = configLoader.parseYaml(patchYaml);
        if (parsedPatch == null) {
            throw new SecurityException("Rule compiler patch was empty");
        }
        assertPatchContainsNoForbiddenSections(parsedPatch);
        assertNoSpelTypeExpressions(parsedPatch);

        ProjectConfig candidate = configLoader.parseYaml(configLoader.toYaml(effectiveConfig));
        if (parsedPatch.getAssertions() != null && !parsedPatch.getAssertions().isEmpty()) {
            List<ProjectConfig.AssertionConfig> next = new ArrayList<>(candidate.getAssertions());
            next.addAll(parsedPatch.getAssertions());
            candidate.setAssertions(next);
        }
        if (parsedPatch.getInvariants() != null && !parsedPatch.getInvariants().isEmpty()) {
            List<dev.sdg.core.config.BusinessInvariantConfig> next = new ArrayList<>(candidate.getInvariants());
            next.addAll(parsedPatch.getInvariants());
            candidate.setInvariants(next);
        }
        if (parsedPatch.getTables() != null) {
            for (Map.Entry<String, TableConfig> entry : parsedPatch.getTables().entrySet()) {
                TableConfig srcTc = entry.getValue();
                if (srcTc == null) continue;
                TableConfig dstTc = candidate.getTables().computeIfAbsent(entry.getKey(), _ -> new TableConfig());
                if (srcTc.getColumns() != null) dstTc.getColumns().putAll(srcTc.getColumns());
                if (!srcTc.getSiblingSplits().isEmpty()) {
                    var list = new ArrayList<>(dstTc.getSiblingSplits());
                    list.addAll(srcTc.getSiblingSplits());
                    dstTc.setSiblingSplits(list);
                }
                if (!srcTc.getStateAccumulators().isEmpty()) {
                    var list = new ArrayList<>(dstTc.getStateAccumulators());
                    list.addAll(srcTc.getStateAccumulators());
                    dstTc.setStateAccumulators(list);
                }
                if (!srcTc.getNonOverlappingRanges().isEmpty()) {
                    var list = new ArrayList<>(dstTc.getNonOverlappingRanges());
                    list.addAll(srcTc.getNonOverlappingRanges());
                    dstTc.setNonOverlappingRanges(list);
                }
                if (!srcTc.getScopedForeignKeys().isEmpty()) {
                    var list = new ArrayList<>(dstTc.getScopedForeignKeys());
                    list.addAll(srcTc.getScopedForeignKeys());
                    dstTc.setScopedForeignKeys(list);
                }
                if (srcTc.getStateMachine() != null) dstTc.setStateMachine(srcTc.getStateMachine());
                if (srcTc.getLifecycleChain() != null) dstTc.setLifecycleChain(srcTc.getLifecycleChain());
            }
        }

        List<ValidationIssue> issues = configLoader.validateDetailed(schema, candidate);
        String summary = meta != null && meta.hasNonNull("summary")
                ? meta.get("summary").asString()
                : "Compiled rule from external assist";
        String ruleKind = meta != null && meta.hasNonNull("ruleKind")
                ? meta.get("ruleKind").asString()
                : "ProjectConfigPatch";
        String targetTable = meta != null && meta.hasNonNull("targetTable")
                ? meta.get("targetTable").asString()
                : null;
        List<String> targetCols = new ArrayList<>();
        if (meta != null && meta.path("targetColumns").isArray()) {
            meta.path("targetColumns").forEach(n -> targetCols.add(n.asString()));
        }
        return new CompileRuleResponse(
                true, summary, ruleKind, targetTable, List.copyOf(targetCols),
                candidate, configLoader.toYaml(candidate), patchYaml, issues, 0.75, List.of());
    }

    private void assertNoSpelTypeExpressions(ProjectConfig parsedPatch) {
        String canonicalYaml = configLoader.toYaml(parsedPatch);
        if (SPEL_TYPE_EXPR.matcher(canonicalYaml).find()) {
            throw new SecurityException("Rule compiler patch rejected: forbidden SpEL type expression T(...)");
        }
        checkTreeForSpelTypeExpr(jsonMapper.valueToTree(parsedPatch));
    }

    private static void checkTreeForSpelTypeExpr(JsonNode node) {
        if (node == null || node.isNull()) {
            return;
        }
        if (node.isString()) {
            if (SPEL_TYPE_EXPR.matcher(node.asString()).find()) {
                throw new SecurityException("Rule compiler patch rejected: forbidden SpEL type expression T(...)");
            }
            return;
        }
        if (node.isArray()) {
            for (JsonNode item : node) {
                checkTreeForSpelTypeExpr(item);
            }
            return;
        }
        if (node.isObject()) {
            for (Map.Entry<String, JsonNode> entry : node.properties()) {
                if (SPEL_TYPE_EXPR.matcher(entry.getKey()).find()) {
                    throw new SecurityException("Rule compiler patch rejected: forbidden SpEL type expression T(...)");
                }
                checkTreeForSpelTypeExpr(entry.getValue());
            }
        }
    }

    private static void assertPatchContainsNoForbiddenSections(ProjectConfig patch) {
        if ((patch.getDataSources() != null && !patch.getDataSources().isEmpty())
                || patch.getMasking() != null
                || (patch.getDdlFiles() != null && !patch.getDdlFiles().isEmpty())
                || (patch.getSubsetTables() != null && !patch.getSubsetTables().isEmpty())) {
            throw new SecurityException("Rule compiler patch may only modify rules, invariants, or assertions");
        }
    }

    private CompileRuleResponse toResponse(RuleNlCompiler.CompileRuleResult res) {
        return new CompileRuleResponse(
                res.matched(),
                res.summary(),
                res.ruleKind(),
                res.targetTable(),
                res.targetColumns(),
                res.candidateConfig(),
                configLoader.toYaml(res.candidateConfig()),
                res.patchYaml(),
                res.issues(),
                res.confidence(),
                res.warnings()
        );
    }

    private static String trimToNull(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }
}
