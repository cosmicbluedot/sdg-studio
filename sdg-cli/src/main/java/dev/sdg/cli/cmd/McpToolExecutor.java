package dev.sdg.cli.cmd;

import dev.sdg.cli.cmd.McpModels.*;
import dev.sdg.cli.cmd.McpWorkspaceJail.McpJailException;
import dev.sdg.core.compiler.RuleNlCompiler;
import dev.sdg.core.config.DataSourceConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.config.ValidationIssue;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.parser.SchemaInputDetector;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.vending.LocalSliceVendor;
import dev.sdg.core.vending.LocalSliceVendor.ProjectSnapshot;
import dev.sdg.core.vending.LocalSliceVendor.VendSliceResult;
import dev.sdg.exporters.LocalSliceFormatter;
import dev.sdg.exporters.LocalSliceFormatter.FormattedSlice;
import dev.sdg.exporters.LocalSliceFormatter.SliceFormat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Executes the 4 strictly allowlisted MCP tools inside {@link McpWorkspaceJail} with zero JDBC,
 * zero secret resolution, zero shell execution, and zero network access.
 */
final class McpToolExecutor {

    static final int MCP_MAX_ROWS_PER_TABLE = 100;
    static final int MCP_MAX_TOTAL_ROWS = 1_000;

    private final McpWorkspaceJail jail;
    private final ProjectConfigLoader configLoader = new ProjectConfigLoader();
    private final RuleNlCompiler ruleCompiler = new RuleNlCompiler();
    private final LocalSliceVendor localVendor = new LocalSliceVendor();

    McpToolExecutor(McpWorkspaceJail jail) {
        this.jail = jail;
    }

    static List<ToolDefinition> toolDefinitions() {
        return List.of(
                new ToolDefinition(
                        "inspect_schema",
                        "Inspect sanitized table, column, primary key, and foreign key metadata from jailed DDL/YAML.",
                        schemaObj(Map.of(
                                "projectPath", Map.of("type", "string", "description", "Path to sdg-project.yaml inside workspace"),
                                "ddlPaths", Map.of("type", "array", "items", Map.of("type", "string"), "description", "DDL file paths inside workspace"),
                                "dialect", Map.of("type", "string", "description", "Optional SQL dialect override")
                        ), List.of())),
                new ToolDefinition(
                        "compile_rule",
                        "Compile a natural-language rule prompt into a schema-grounded YAML patch without mutating files.",
                        schemaObj(Map.of(
                                "prompt", Map.of("type", "string", "description", "Natural-language rule description"),
                                "projectPath", Map.of("type", "string", "description", "Optional path to sdg-project.yaml inside workspace"),
                                "ddlPaths", Map.of("type", "array", "items", Map.of("type", "string"), "description", "Optional DDL file paths inside workspace"),
                                "dialect", Map.of("type", "string", "description", "Optional SQL dialect override"),
                                "tableHint", Map.of("type", "string", "description", "Optional target table hint")
                        ), List.of("prompt"))),
                new ToolDefinition(
                        "validate",
                        "Validate a jailed sdg-project.yaml configuration against its jailed DDL schema.",
                        schemaObj(Map.of(
                                "projectPath", Map.of("type", "string", "description", "Path to sdg-project.yaml inside workspace (default: sdg-project.yaml)"),
                                "ddlPaths", Map.of("type", "array", "items", Map.of("type", "string"), "description", "Optional override DDL file paths"),
                                "dialect", Map.of("type", "string", "description", "Optional SQL dialect override"),
                                "strict", Map.of("type", "boolean", "description", "Treat warnings as validation failures")
                        ), List.of())),
                new ToolDefinition(
                        "vend_slice",
                        "Vend a bounded synthetic mini-graph offline via LocalSliceVendor (rowsPerTable <= 100, totalRows <= 1000).",
                        schemaObj(Map.of(
                                "projectPath", Map.of("type", "string", "description", "Path to sdg-project.yaml inside workspace (default: sdg-project.yaml)"),
                                "rowsPerTable", Map.of("type", "integer", "minimum", 1, "maximum", MCP_MAX_ROWS_PER_TABLE, "description", "Rows per table (1..100)"),
                                "seed", Map.of("type", "integer", "description", "Optional deterministic RNG seed"),
                                "subsetTables", Map.of("type", "array", "items", Map.of("type", "string"), "description", "Optional table subset"),
                                "includeChildTables", Map.of("type", "boolean", "description", "Include child tables for subsetTables"),
                                "format", Map.of("type", "string", "enum", List.of("JSON", "SQL", "CSV"), "description", "Output format")
                        ), List.of()))
        );
    }

    Object execute(String toolName, Map<String, Object> args) throws IOException {
        Map<String, Object> safeArgs = args == null ? Map.of() : args;
        McpWorkspaceJail.rejectForbiddenArgs(safeArgs);
        return switch (toolName) {
            case "inspect_schema" -> inspectSchema(safeArgs);
            case "compile_rule" -> compileRule(safeArgs);
            case "validate" -> validateProject(safeArgs);
            case "vend_slice" -> vendSlice(safeArgs);
            default -> throw new McpJailException(McpWorkspaceJail.INVALID_PARAMS, "Unknown tool: " + toolName);
        };
    }

    private InspectSchemaOutput inspectSchema(Map<String, Object> args) throws IOException {
        LoadedWorkspace ws = loadWorkspace(args, false, true);
        List<SchemaTableInfo> tables = new ArrayList<>(ws.schema().allTables().size());
        for (TableDef t : ws.schema().allTables()) {
            List<SchemaColumnInfo> cols = t.columns().stream()
                    .map(c -> new SchemaColumnInfo(
                            c.name(), c.rawSqlType(), c.logicalType().name(), c.nullable(),
                            c.length(), c.precision(), c.scale(), c.identity(), c.computed()))
                    .toList();
            List<SchemaForeignKeyInfo> fks = t.foreignKeys().stream()
                    .map(fk -> new SchemaForeignKeyInfo(
                            fk.name(), fk.sourceColumns(), fk.targetTable().qualifiedName(),
                            fk.targetColumns(), fk.logical()))
                    .toList();
            tables.add(new SchemaTableInfo(
                    t.id().qualifiedName(), t.id().schema(), t.id().name(), t.primaryKeyColumns(), cols, fks));
        }
        return new InspectSchemaOutput(ws.schema().dialectId().id(), tables.size(), tables);
    }

    private CompileRuleOutput compileRule(Map<String, Object> args) throws IOException {
        String prompt = optionalString(args, "prompt");
        if (prompt == null || prompt.isBlank()) {
            throw new McpJailException(McpWorkspaceJail.INVALID_PARAMS, "Parameter 'prompt' must not be blank.");
        }
        String tableHint = optionalString(args, "tableHint");
        LoadedWorkspace ws = loadWorkspace(args, false, true);
        RuleNlCompiler.CompileRuleResult res = ruleCompiler.compile(ws.schema(), ws.config(), prompt, tableHint);
        return new CompileRuleOutput(
                res.matched(), res.summary(), res.ruleKind(), res.targetTable(), res.targetColumns(),
                res.patchYaml(), res.confidence(), res.issues(), res.warnings());
    }

    private ValidateOutput validateProject(Map<String, Object> args) throws IOException {
        boolean strict = optionalBoolean(args, "strict", false);
        LoadedWorkspace ws = loadWorkspace(args, true, true);
        List<ValidationIssue> issues = configLoader.validateDetailed(ws.schema(), ws.config());
        int errors = (int) issues.stream().filter(i -> i.severity() == ValidationIssue.Severity.ERROR).count();
        int warnings = (int) issues.stream().filter(i -> i.severity() == ValidationIssue.Severity.WARNING).count();
        boolean valid = errors == 0 && (!strict || warnings == 0);
        return new ValidateOutput(valid, ws.schema().tableCount(), errors, warnings, issues);
    }

    private VendSliceOutput vendSlice(Map<String, Object> args) throws IOException {
        int rowsPerTable = optionalInt(args, "rowsPerTable", 1);
        if (rowsPerTable < 1 || rowsPerTable > MCP_MAX_ROWS_PER_TABLE) {
            throw new McpJailException(McpWorkspaceJail.INVALID_PARAMS,
                    "rowsPerTable must be between 1 and " + MCP_MAX_ROWS_PER_TABLE + " in sdg mcp.");
        }
        Long seedOverride = optionalLong(args, "seed");
        List<String> subsetTables = optionalStringList(args, "subsetTables");
        boolean includeChildren = optionalBoolean(args, "includeChildTables", true);
        SliceFormat format = parseSliceFormat(optionalString(args, "format"));

        LoadedWorkspace ws = loadWorkspace(args, true, false);
        ProjectSnapshot snap = localVendor.resolveSnapshot(ws.configDir(), ws.rawYaml(), ws.schema());
        long effectiveSeed = seedOverride != null ? seedOverride : snap.defaultSeed();
        ProjectConfig vendCfg = localVendor.prepareVendingConfig(
                snap, effectiveSeed, rowsPerTable, subsetTables, includeChildren);
        GenerationPlan plan = localVendor.resolvePlan(snap, vendCfg, !subsetTables.isEmpty());
        VendSliceResult rawPayload = localVendor.generatePayload(
                snap.schema(), vendCfg, ws.configDir(), effectiveSeed);
        VendSliceResult bounded = capTotalRows(rawPayload, MCP_MAX_TOTAL_ROWS);
        FormattedSlice formatted = LocalSliceFormatter.format(snap.schema(), vendCfg, plan, bounded, format);

        return new VendSliceOutput(
                bounded.seed(), bounded.durationMs(), format.name(), bounded.qualityPassed(), bounded.truncated(),
                bounded.rowCounts(), bounded.columns(), bounded.tables(),
                formatted.formattedText(), formatted.formattedFiles());
    }

    private record LoadedWorkspace(ProjectConfig config, Path configDir, String rawYaml, SchemaModel schema) {}

    private LoadedWorkspace loadWorkspace(
            Map<String, Object> args,
            boolean requireProject,
            boolean allowFallbackDefaultProject
    ) throws IOException {
        String projectPathStr = optionalString(args, "projectPath");
        List<String> ddlPathStrings = optionalStringList(args, "ddlPaths");
        DialectId dialectOverride = parseOptionalDialect(optionalString(args, "dialect"));

        if (projectPathStr == null && requireProject) {
            projectPathStr = "sdg-project.yaml";
        } else if (projectPathStr == null && ddlPathStrings.isEmpty() && allowFallbackDefaultProject) {
            if (Files.exists(jail.workspaceRoot().resolve("sdg-project.yaml"), LinkOption.NOFOLLOW_LINKS)) {
                projectPathStr = "sdg-project.yaml";
            } else if (Files.exists(jail.workspaceRoot().resolve("schema.sql"), LinkOption.NOFOLLOW_LINKS)) {
                ddlPathStrings = List.of("schema.sql");
            }
        }

        if (projectPathStr == null && ddlPathStrings.isEmpty()) {
            throw new McpJailException(McpWorkspaceJail.INVALID_PARAMS,
                    "Specify 'projectPath' or 'ddlPaths' inside the workspace.");
        }

        if (projectPathStr == null) {
            List<Path> jailedDdls = resolveExplicitDdls(ddlPathStrings);
            DialectId effective = dialectOverride != null ? dialectOverride : DialectId.GENERIC;
            SchemaModel schema = SchemaInputDetector.parse(jailedDdls, effective);
            return new LoadedWorkspace(null, jail.workspaceRoot(), null, schema);
        }

        Path jailedYaml = jail.resolveExistingFile(projectPathStr, "projectPath");
        Path configDir = jailedYaml.getParent() != null ? jailedYaml.getParent() : jail.workspaceRoot();
        String rawYaml = Files.readString(jailedYaml, StandardCharsets.UTF_8);
        ProjectConfig cfg = configLoader.parseYaml(rawYaml);
        if (cfg == null) {
            throw new McpJailException(McpWorkspaceJail.INVALID_PARAMS, "Empty project configuration: " + projectPathStr);
        }

        List<Path> configDdls = jail.validateProjectConfigAndCollectDdls(cfg, configDir, !ddlPathStrings.isEmpty());
        DialectId baseDialect = dialectOverride != null ? dialectOverride : cfg.getDialectId();

        SchemaModel rawSchema;
        if (!ddlPathStrings.isEmpty()) {
            List<Path> explicitDdls = resolveExplicitDdls(ddlPathStrings);
            rawSchema = SchemaInputDetector.parse(explicitDdls, baseDialect);
        } else if (cfg.getDataSources() != null && !cfg.getDataSources().isEmpty()) {
            Map<String, SchemaModel> byDs = new LinkedHashMap<>();
            for (DataSourceConfig ds : cfg.getDataSources()) {
                List<Path> dsDdls = new ArrayList<>();
                if (ds.getDdlFiles() != null) {
                    for (String rel : ds.getDdlFiles()) {
                        if (rel == null || rel.isBlank()) continue;
                        dsDdls.add(jail.resolveExistingFile(configDir, rel, "dataSources.ddlFiles"));
                    }
                }
                DialectId dsDialect = ds.getDialectId() != null ? ds.getDialectId() : baseDialect;
                byDs.put(ds.getId(), dsDdls.isEmpty()
                        ? new SchemaModel(dsDialect, List.of())
                        : SchemaInputDetector.parse(dsDdls, dsDialect));
            }
            rawSchema = SchemaModel.merge(baseDialect, byDs);
        } else if (!configDdls.isEmpty()) {
            rawSchema = SchemaInputDetector.parse(configDdls, baseDialect);
        } else {
            throw new McpJailException(McpWorkspaceJail.INVALID_PARAMS,
                    "No DDL files found for project configuration: " + projectPathStr);
        }

        SchemaModel enriched = DependencyPlanner.enrichWithLogicalForeignKeys(rawSchema, cfg);
        return new LoadedWorkspace(cfg, configDir, rawYaml, enriched);
    }

    private List<Path> resolveExplicitDdls(List<String> ddlPathStrings) {
        List<Path> resolved = new ArrayList<>(ddlPathStrings.size());
        for (String p : ddlPathStrings) {
            resolved.add(jail.resolveExistingFile(p, "ddlPaths"));
        }
        return resolved;
    }

    private static VendSliceResult capTotalRows(VendSliceResult raw, int maxTotalRows) {
        int sum = raw.rowCounts().values().stream().mapToInt(Integer::intValue).sum();
        if (sum <= maxTotalRows) {
            return raw;
        }
        Map<String, List<Map<String, Object>>> cappedTables = new LinkedHashMap<>();
        Map<String, Integer> cappedCounts = new LinkedHashMap<>();
        int remaining = maxTotalRows;
        for (Map.Entry<String, List<Map<String, Object>>> entry : raw.tables().entrySet()) {
            List<Map<String, Object>> rows = entry.getValue();
            if (remaining <= 0 || rows == null || rows.isEmpty()) {
                cappedTables.put(entry.getKey(), List.of());
                cappedCounts.put(entry.getKey(), 0);
                continue;
            }
            int take = Math.min(remaining, rows.size());
            cappedTables.put(entry.getKey(), List.copyOf(rows.subList(0, take)));
            cappedCounts.put(entry.getKey(), take);
            remaining -= take;
        }
        return new VendSliceResult(
                raw.seed(), raw.durationMs(), raw.qualityPassed(),
                raw.columns(), cappedTables, cappedCounts, true);
    }

    private static Map<String, Object> schemaObj(Map<String, Object> props, List<String> required) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "object");
        m.put("properties", props);
        if (!required.isEmpty()) {
            m.put("required", required);
        }
        m.put("additionalProperties", false);
        return m;
    }

    private static String optionalString(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null) return null;
        if (!(v instanceof String s)) {
            throw new McpJailException(McpWorkspaceJail.INVALID_PARAMS, "Parameter '" + key + "' must be a string.");
        }
        return s.isBlank() ? null : s.trim();
    }

    private static List<String> optionalStringList(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null) return List.of();
        if (!(v instanceof List<?> list)) {
            throw new McpJailException(McpWorkspaceJail.INVALID_PARAMS, "Parameter '" + key + "' must be an array of strings.");
        }
        List<String> out = new ArrayList<>(list.size());
        for (Object item : list) {
            if (!(item instanceof String s) || s.isBlank()) {
                throw new McpJailException(McpWorkspaceJail.INVALID_PARAMS,
                        "All entries in '" + key + "' must be non-blank strings.");
            }
            McpWorkspaceJail.rejectSecretOrJdbcString(s, key);
            out.add(s.trim());
        }
        return out;
    }

    private static boolean optionalBoolean(Map<String, Object> args, String key, boolean fallback) {
        Object v = args.get(key);
        if (v == null) return fallback;
        if (v instanceof Boolean b) return b;
        throw new McpJailException(McpWorkspaceJail.INVALID_PARAMS, "Parameter '" + key + "' must be a boolean.");
    }

    private static int optionalInt(Map<String, Object> args, String key, int fallback) {
        Object v = args.get(key);
        if (v == null) return fallback;
        if (v instanceof Number n && !(v instanceof Double || v instanceof Float)) {
            long lv = n.longValue();
            if (lv < Integer.MIN_VALUE || lv > Integer.MAX_VALUE) {
                throw new McpJailException(McpWorkspaceJail.INVALID_PARAMS, "Parameter '" + key + "' out of int range.");
            }
            return (int) lv;
        }
        throw new McpJailException(McpWorkspaceJail.INVALID_PARAMS, "Parameter '" + key + "' must be an integer.");
    }

    private static Long optionalLong(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null) return null;
        if (v instanceof Number n && !(v instanceof Double || v instanceof Float)) {
            return n.longValue();
        }
        throw new McpJailException(McpWorkspaceJail.INVALID_PARAMS, "Parameter '" + key + "' must be an integer.");
    }

    private static DialectId parseOptionalDialect(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            DialectId id = DialectId.of(raw);
            if (!DialectRegistry.registeredIds().contains(id.id())) {
                throw new McpJailException(McpWorkspaceJail.INVALID_PARAMS, "Unsupported dialect: " + raw);
            }
            return id;
        } catch (IllegalArgumentException ex) {
            throw new McpJailException(McpWorkspaceJail.INVALID_PARAMS, "Unsupported dialect: " + raw);
        }
    }

    private static SliceFormat parseSliceFormat(String raw) {
        if (raw == null || raw.isBlank()) return SliceFormat.JSON;
        try {
            return SliceFormat.parseOrDefault(raw, SliceFormat.JSON);
        } catch (IllegalArgumentException ex) {
            throw new McpJailException(McpWorkspaceJail.INVALID_PARAMS, "Unsupported format (expected JSON, SQL, or CSV): " + raw);
        }
    }
}
