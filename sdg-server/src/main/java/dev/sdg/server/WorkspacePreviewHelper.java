package dev.sdg.server;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.config.SmartRuleSuggester;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.generator.ExistingKeyProvider;
import dev.sdg.core.generator.GeneratedRow;
import dev.sdg.core.generator.RowSink;
import dev.sdg.core.generator.SyntheticDataGenerator;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Package-private collaborator for in-memory table/graph sampling previews, PII detection,
 * and smart rule suggestion generation.
 */
final class WorkspacePreviewHelper {

    private final ProjectConfigLoader configLoader;
    private final DependencyPlanner planner;
    private final SyntheticDataGenerator generator;
    private final WorkspaceSchemaConfigHelper schemaConfig;

    WorkspacePreviewHelper(
            ProjectConfigLoader configLoader,
            DependencyPlanner planner,
            SyntheticDataGenerator generator,
            WorkspaceSchemaConfigHelper schemaConfig
    ) {
        this.configLoader = configLoader;
        this.planner = planner;
        this.generator = generator;
        this.schemaConfig = schemaConfig;
    }

    ApiDtos.PreviewResponse previewTable(String name, ApiDtos.PreviewRequest req) throws IOException {
        String safeName = WorkspaceService.sanitizeWorkspaceName(name);
        ProjectConfig cfg = req.configOverride() != null ? req.configOverride() : schemaConfig.getConfig(safeName);
        SchemaModel schema = schemaConfig.resolveSchema(safeName, cfg);
        TableDef table = schema.findTable(req.table())
                .orElseThrow(() -> new IllegalArgumentException("Table not found: " + req.table()));
        int sampleSize = req.sampleSize() != null ? Math.clamp(req.sampleSize(), 1, 50) : 10;

        List<GeneratedRow> rows = generator.previewTable(
                schema, cfg, table.id(), sampleSize, schemaConfig.resolveWorkspaceDir(safeName));
        List<String> cols = table.generatableColumns().stream().map(ColumnDef::name).toList();
        List<Map<String, Object>> rawRows = rows.stream().map(GeneratedRow::values).toList();
        return new ApiDtos.PreviewResponse(table.id().qualifiedName(), cols, rawRows);
    }

    ApiDtos.GraphPreviewResponse previewConnectedGraph(String name, ApiDtos.GraphPreviewRequest req) throws IOException {
        String safeName = WorkspaceService.sanitizeWorkspaceName(name);
        ProjectConfig baseCfg = schemaConfig.getConfig(safeName);
        ProjectConfig cfg = configLoader.parseYaml(configLoader.toYaml(baseCfg));
        SchemaModel schema = schemaConfig.resolveSchema(safeName, cfg);
        int perTable = (req != null && req.rowsPerTable() != null) ? Math.clamp(req.rowsPerTable(), 1, 10) : 4;

        cfg.setDefaultRows(perTable);
        if (req != null && req.subsetTables() != null && !req.subsetTables().isEmpty()) {
            cfg.setSubsetTables(List.copyOf(req.subsetTables()));
            if (req.includeChildTables() != null) cfg.setIncludeChildTables(req.includeChildTables());
        }
        for (TableDef t : schema.allTables()) {
            var tc = cfg.findTableConfig(t.id()).orElse(null);
            if (tc != null) {
                if (tc.getRows() != null && tc.getRows() > perTable) tc.setRows(perTable);
                if (tc.getMinPerParent() != null && tc.getMinPerParent() > 2) tc.setMinPerParent(1);
                if (tc.getMaxPerParent() != null && tc.getMaxPerParent() > 2) tc.setMaxPerParent(2);
            }
        }

        Map<String, List<String>> colsByTable = new LinkedHashMap<>();
        Map<String, List<Map<String, Object>>> rowsByTable = new LinkedHashMap<>();
        RowSink collector = new RowSink() {
            @Override
            public void onTableStart(TableDef table, TableMode mode) {
                if (mode == TableMode.SKIP || mode == TableMode.EXISTING_DB) return;
                String key = table.id().qualifiedName();
                colsByTable.put(key, table.generatableColumns().stream().map(ColumnDef::name).toList());
                rowsByTable.put(key, new ArrayList<>());
            }

            @Override
            public void onRow(GeneratedRow row) {
                List<Map<String, Object>> bucket = rowsByTable.get(row.tableId().qualifiedName());
                if (bucket != null && bucket.size() < 12) {
                    bucket.add(new LinkedHashMap<>(row.values()));
                }
            }

            @Override
            public void onDeferredUpdate(TableId tableId, Map<String, Object> pkValues, Map<String, Object> updates) {
                List<Map<String, Object>> bucket = rowsByTable.get(tableId.qualifiedName());
                if (bucket == null) return;
                for (Map<String, Object> r : bucket) {
                    boolean match = pkValues.entrySet().stream()
                            .allMatch(pk -> Objects.equals(r.get(pk.getKey()), pk.getValue()));
                    if (match) {
                        r.putAll(updates);
                        break;
                    }
                }
            }
        };

        generator.generate(schema, cfg, collector, schemaConfig.resolveWorkspaceDir(safeName), ExistingKeyProvider.EMPTY);

        List<ApiDtos.PreviewResponse> previews = new ArrayList<>();
        colsByTable.forEach((tbl, cols) ->
                previews.add(new ApiDtos.PreviewResponse(tbl, cols, rowsByTable.getOrDefault(tbl, List.of()))));
        return new ApiDtos.GraphPreviewResponse(previews);
    }

    List<DataMasker.DetectedPiiColumn> detectPiiColumns(String name) throws IOException {
        String safeName = WorkspaceService.sanitizeWorkspaceName(name);
        ProjectConfig cfg = schemaConfig.getConfig(safeName);
        SchemaModel schema = schemaConfig.resolveSchema(safeName, cfg);
        return DataMasker.detectPiiColumns(schema.allTables());
    }

    SmartRuleSuggester.SuggestionResult suggestSmartRules(String name, boolean apply) throws IOException {
        String safeName = WorkspaceService.sanitizeWorkspaceName(name);
        ProjectConfig cfg = schemaConfig.getConfig(safeName);
        SchemaModel rawSchema = schemaConfig.resolveSchema(safeName, cfg);
        GenerationPlan plan = rawSchema.tableCount() > 0
                ? planner.plan(rawSchema, cfg)
                : new GenerationPlan(List.of(), List.of(), List.of());
        SchemaModel enriched = new SchemaModel(
                rawSchema.dialect(),
                plan.insertOrder().stream().map(tp -> tp.table()).toList(),
                rawSchema.dataSourceDialects()
        );
        SmartRuleSuggester.SuggestionResult res = new SmartRuleSuggester().suggest(enriched, cfg);
        if (apply && !res.suggestions().isEmpty()) {
            schemaConfig.saveConfig(safeName, res.suggestedConfig());
        }
        return res;
    }
}
