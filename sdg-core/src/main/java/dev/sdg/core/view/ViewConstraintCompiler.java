package dev.sdg.core.view;

import dev.sdg.core.api.PublicApi;
import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.config.RowInvariantConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;
import dev.sdg.core.view.ViewColumnRuleBuilder.ColSpec;
import dev.sdg.core.view.ViewSynthesisModels.ApplyMode;
import dev.sdg.core.view.ViewSynthesisModels.PredicateStatus;
import dev.sdg.core.view.ViewSynthesisModels.ViewAnalysis;
import dev.sdg.core.view.ViewSynthesisModels.ViewJoinEdge;
import dev.sdg.core.view.ViewSynthesisModels.ViewJoinKind;
import dev.sdg.core.view.ViewSynthesisModels.ViewPredicate;
import dev.sdg.core.view.ViewSynthesisModels.ViewSynthesisOptions;
import dev.sdg.core.view.ViewSynthesisModels.ViewSynthesisPlan;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Compiles a {@link ViewAnalysis} (or raw view SQL) into a non-destructive {@link ProjectConfig}
 * supporting both {@link ApplyMode#MERGE_PROJECT_RULES} and {@link ApplyMode#SAVE_SCENARIO},
 * validates the resulting configuration, and runs an in-memory projection preview.
 */
@PublicApi
public final class ViewConstraintCompiler {

    private final SqlViewAnalyzer analyzer = new SqlViewAnalyzer();
    private final ProjectConfigLoader configLoader = new ProjectConfigLoader();

    public ViewSynthesisPlan compile(
            String viewSql, SchemaModel schema, ProjectConfig baseConfig, ViewSynthesisOptions options
    ) {
        ViewAnalysis analysis = analyzer.analyze(viewSql, schema);
        return compile(analysis, schema, baseConfig, options);
    }

    public ViewSynthesisPlan compile(
            ViewAnalysis analysis, SchemaModel schema, ProjectConfig baseConfig, ViewSynthesisOptions options
    ) {
        Objects.requireNonNull(analysis, "analysis must not be null");
        Objects.requireNonNull(schema, "schema must not be null");
        ViewSynthesisOptions opts = options != null ? options : ViewSynthesisOptions.defaults();
        ProjectConfig src = baseConfig != null ? baseConfig : new ProjectConfig();
        ProjectConfig compiled = configLoader.parseYaml(configLoader.toYaml(src));
        SchemaModel enriched = DependencyPlanner.enrichWithLogicalForeignKeys(schema, compiled);

        List<String> baseTables = resolveBaseTables(analysis, enriched);
        List<String> requiredParentTables = resolveRequiredParents(baseTables, enriched, compiled);
        List<String> compilerIssues = new ArrayList<>();
        List<String> appliedSummaries = new ArrayList<>();

        Set<String> antiJoinTables = new LinkedHashSet<>();
        Map<String, ChildCardReq> childCardReqs = new LinkedHashMap<>();
        collectJoinCardinalities(analysis.joins(), enriched, antiJoinTables, childCardReqs);

        Map<String, Map<String, ColSpec>> specsByTable = new LinkedHashMap<>();
        Map<String, List<ViewPredicate>> crossColByTable = new LinkedHashMap<>();
        List<ViewPredicate> havingSums = new ArrayList<>();

        for (ViewPredicate p : analysis.predicates()) {
            if (p.status() == PredicateStatus.UNSUPPORTED_MANUAL || p.targetTable() == null) continue;
            String tblKey = canonicalTableName(p.targetTable(), enriched);
            if (tblKey == null) continue;
            if ("ANTI_JOIN_IS_NULL".equals(p.operator())) {
                antiJoinTables.add(tblKey);
                continue;
            }
            if ("HAVING_COUNT".equals(p.operator()) && !p.literalValues().isEmpty()) {
                int minC = Math.max(1, Integer.parseInt(p.literalValues().getFirst()));
                ChildCardReq prev = childCardReqs.get(tblKey);
                String parent = prev != null ? prev.parentTable : findParentForChild(tblKey, analysis.joins(), enriched);
                childCardReqs.put(tblKey, new ChildCardReq(parent, Math.max(minC, prev != null ? prev.minPerParent : 1)));
                continue;
            }
            if ("HAVING_SUM".equals(p.operator())) {
                havingSums.add(p);
                continue;
            }
            if (p.targetColumn() == null) continue;
            if (p.rhsTable() != null && p.rhsColumn() != null) {
                if (p.rhsTable().equalsIgnoreCase(p.targetTable())) {
                    crossColByTable.computeIfAbsent(tblKey, _ -> new ArrayList<>()).add(p);
                }
                continue;
            }
            TableDef td = enriched.findTable(tblKey).orElse(null);
            ColumnDef cd = td != null ? td.findColumn(p.targetColumn()).orElse(null) : null;
            if (cd != null) {
                ColSpec spec = specsByTable.computeIfAbsent(tblKey, _ -> new LinkedHashMap<>())
                        .computeIfAbsent(cd.name(), _ -> new ColSpec());
                ViewColumnRuleBuilder.absorbPredicate(spec, p, cd);
            }
        }

        applyHavingSumFloors(havingSums, enriched, analysis.joins(), specsByTable, childCardReqs);

        Map<String, Map<String, ColumnRuleConfig>> compiledColRules = new LinkedHashMap<>();
        Map<String, List<RowInvariantConfig>> compiledInvariants = new LinkedHashMap<>();
        LocalDate refDate = ViewSqlLiterals.resolveReferenceDate(compiled);

        for (String tblName : baseTables) {
            TableDef td = enriched.findTable(tblName).orElse(null);
            if (td == null) continue;
            Map<String, ColumnRuleConfig> tableRules = new LinkedHashMap<>();
            Map<String, ColSpec> colSpecs = specsByTable.getOrDefault(tblName, Map.of());
            for (Map.Entry<String, ColSpec> entry : colSpecs.entrySet()) {
                ColumnDef cd = td.findColumn(entry.getKey()).orElse(null);
                if (cd == null) continue;
                ColumnRuleConfig baseRule = compiled.resolveColumnRule(td.id(), cd.name()).orElse(null);
                ColumnRuleConfig rule = ViewColumnRuleBuilder.buildColumnRule(
                        td, cd, entry.getValue(), baseRule, refDate, compilerIssues);
                if (rule != null) {
                    tableRules.put(cd.name(), rule);
                    appliedSummaries.add(tblName + "." + cd.name() + " -> " + ViewColumnRuleBuilder.summarizeRule(rule));
                }
            }
            List<ViewPredicate> crossPreds = crossColByTable.getOrDefault(tblName, List.of());
            ViewColumnRuleBuilder.compileCrossColumnPredicates(td, crossPreds, tableRules,
                    compiledInvariants.computeIfAbsent(tblName, _ -> new ArrayList<>()),
                    opts.applyMode(), appliedSummaries);
            if (!tableRules.isEmpty()) {
                compiledColRules.put(tblName, tableRules);
            }
        }

        applyToProjectConfig(compiled, opts, analysis.viewName(), baseTables, requiredParentTables,
                antiJoinTables, childCardReqs, compiledColRules, compiledInvariants, appliedSummaries);

        List<String> validationIssues = new ArrayList<>(compilerIssues);
        validationIssues.addAll(configLoader.validate(enriched, compiled));

        ViewPreviewSimulator.SimulationResult sim = ViewPreviewSimulator.simulate(
                analysis, enriched, compiled, baseTables, opts, validationIssues, configLoader);

        return new ViewSynthesisPlan(
                analysis.viewName(),
                opts.applyMode(),
                baseTables,
                requiredParentTables,
                analysis,
                compiled,
                validationIssues,
                appliedSummaries,
                sim.previewColumns(),
                sim.previewViewRows(),
                sim.matchedRows(),
                sim.evaluatedRows(),
                sim.previewBaseTableRows()
        );
    }

    private void applyToProjectConfig(
            ProjectConfig compiled,
            ViewSynthesisOptions opts,
            String viewName,
            List<String> baseTables,
            List<String> requiredParentTables,
            Set<String> antiJoinTables,
            Map<String, ChildCardReq> childCardReqs,
            Map<String, Map<String, ColumnRuleConfig>> compiledColRules,
            Map<String, List<RowInvariantConfig>> compiledInvariants,
            List<String> summaries
    ) {
        ensureProjectTablesContain(compiled, baseTables, requiredParentTables);
        ensureTablesGenerated(compiled, baseTables, requiredParentTables);

        if (opts.applyMode() == ApplyMode.MERGE_PROJECT_RULES) {
            if (!baseTables.isEmpty()) {
                compiled.setSubsetTables(new ArrayList<>(baseTables));
            }
            for (Map.Entry<String, Map<String, ColumnRuleConfig>> e : compiledColRules.entrySet()) {
                TableConfig tc = getOrCreateTableConfig(compiled, e.getKey());
                for (Map.Entry<String, ColumnRuleConfig> colEntry : e.getValue().entrySet()) {
                    putColumnCaseInsensitive(tc.getColumns(), colEntry.getKey(), colEntry.getValue());
                }
            }
            for (Map.Entry<String, List<RowInvariantConfig>> e : compiledInvariants.entrySet()) {
                if (e.getValue().isEmpty()) continue;
                TableConfig tc = getOrCreateTableConfig(compiled, e.getKey());
                List<RowInvariantConfig> existing = new ArrayList<>(tc.getRowInvariants());
                for (RowInvariantConfig inv : e.getValue()) {
                    boolean dup = existing.stream().anyMatch(x -> inv.getExpression().equals(x.getExpression()));
                    if (!dup) existing.add(inv);
                }
                tc.setRowInvariants(existing);
            }
        } else {
            String scenarioName = opts.effectiveScenarioName(viewName);
            int minTableRows = opts.scenarioCount() + 10;
            for (String tbl : baseTables) {
                if (antiJoinTables.contains(tbl)) continue;
                TableConfig tc = getOrCreateTableConfig(compiled, tbl);
                if (tc.getRows() == null || tc.getRows() < minTableRows) {
                    tc.setRows(minTableRows);
                }
                Map<String, ColumnRuleConfig> overrides = compiledColRules.getOrDefault(tbl, Map.of());
                if (!overrides.isEmpty() || childCardReqs.containsKey(tbl)) {
                    TableConfig.ScenarioConfig sc = new TableConfig.ScenarioConfig();
                    sc.setName(scenarioName);
                    sc.setCount(Math.max(1, opts.scenarioCount()));
                    sc.setColumnOverrides(new LinkedHashMap<>(overrides));
                    upsertScenario(tc, sc);
                    summaries.add(tbl + " scenario '" + scenarioName + "' (" + sc.getCount() + " rows, "
                            + overrides.size() + " column overrides)");
                }
            }
        }

        for (String antiTbl : antiJoinTables) {
            TableConfig tc = getOrCreateTableConfig(compiled, antiTbl);
            tc.setMinPerParent(0);
            tc.setMaxPerParent(0);
            tc.setRows(0);
            summaries.add(antiTbl + " -> anti-join cardinality [0..0] per parent");
        }
        for (Map.Entry<String, ChildCardReq> e : childCardReqs.entrySet()) {
            String childTbl = e.getKey();
            if (antiJoinTables.contains(childTbl)) continue;
            ChildCardReq req = e.getValue();
            TableConfig tc = getOrCreateTableConfig(compiled, childTbl);
            int minP = Math.max(req.minPerParent, tc.getMinPerParent() != null ? tc.getMinPerParent() : 0);
            int maxP = Math.max(minP + 1, tc.getMaxPerParent() != null ? tc.getMaxPerParent() : minP + 2);
            tc.setMinPerParent(minP);
            tc.setMaxPerParent(maxP);
            if (req.parentTable != null && (tc.getParentTable() == null || tc.getParentTable().isBlank())) {
                tc.setParentTable(req.parentTable);
            }
            summaries.add(childTbl + " -> cardinality [" + minP + ".." + maxP + "] per parent"
                    + (req.parentTable != null ? " (" + req.parentTable + ")" : ""));
        }
    }

    private static void applyHavingSumFloors(
            List<ViewPredicate> havingSums,
            SchemaModel schema,
            List<ViewJoinEdge> joins,
            Map<String, Map<String, ColSpec>> specsByTable,
            Map<String, ChildCardReq> childCardReqs
    ) {
        for (ViewPredicate p : havingSums) {
            if (p.literalValues().size() < 2 || p.targetTable() == null || p.targetColumn() == null) continue;
            String tblKey = canonicalTableName(p.targetTable(), schema);
            if (tblKey == null) continue;
            TableDef td = schema.findTable(tblKey).orElse(null);
            ColumnDef cd = td != null ? td.findColumn(p.targetColumn()).orElse(null) : null;
            if (cd == null) continue;

            boolean strict = ">".equals(p.literalValues().get(0));
            BigDecimal threshold = ViewSqlLiterals.tryBigDecimal(p.literalValues().get(1));
            if (threshold == null) continue;
            BigDecimal needed = strict ? threshold.add(BigDecimal.ONE) : threshold;

            ColSpec spec = specsByTable.computeIfAbsent(tblKey, _ -> new LinkedHashMap<>())
                    .computeIfAbsent(cd.name(), _ -> new ColSpec());
            String parent = findParentForChild(tblKey, joins, schema);
            if (parent != null) {
                ChildCardReq prev = childCardReqs.get(tblKey);
                int minPerParent = Math.max(2, prev != null ? prev.minPerParent : 2);
                BigDecimal floor = needed.divide(BigDecimal.valueOf(minPerParent), 0, RoundingMode.CEILING)
                        .max(BigDecimal.ONE);
                if (spec.numMax != null && floor.compareTo(spec.numMax) > 0 && spec.numMax.signum() > 0) {
                    minPerParent = Math.max(minPerParent, (int) Math.ceil(needed.doubleValue() / spec.numMax.doubleValue()) + 1);
                    floor = spec.numMax.multiply(new BigDecimal("0.75")).setScale(0, RoundingMode.CEILING).max(BigDecimal.ONE);
                }
                childCardReqs.put(tblKey, new ChildCardReq(parent, minPerParent));
                spec.tightenNumericMin(floor, false);
            } else {
                spec.tightenNumericMin(needed.max(BigDecimal.ONE), false);
            }
            spec.hasNonNullPredicate = true;
        }
    }

    private static void collectJoinCardinalities(
            List<ViewJoinEdge> joins, SchemaModel schema,
            Set<String> antiJoinTables, Map<String, ChildCardReq> childCardReqs
    ) {
        for (ViewJoinEdge edge : joins) {
            if (edge.kind() == ViewJoinKind.ANTI_LEFT && edge.rightTable() != null) {
                String rt = canonicalTableName(edge.rightTable(), schema);
                if (rt != null) antiJoinTables.add(rt);
                continue;
            }
            if (edge.kind() != ViewJoinKind.INNER || edge.leftTable() == null || edge.rightTable() == null) continue;
            TableDef lt = schema.findTable(edge.leftTable()).orElse(null);
            TableDef rt = schema.findTable(edge.rightTable()).orElse(null);
            if (lt == null || rt == null) continue;
            if (hasFkTo(rt, lt)) {
                childCardReqs.putIfAbsent(rt.id().qualifiedName(), new ChildCardReq(lt.id().qualifiedName(), 1));
            } else if (hasFkTo(lt, rt)) {
                childCardReqs.putIfAbsent(lt.id().qualifiedName(), new ChildCardReq(rt.id().qualifiedName(), 1));
            }
        }
    }

    private static List<String> resolveBaseTables(ViewAnalysis analysis, SchemaModel schema) {
        Set<String> seen = new LinkedHashSet<>();
        for (String t : analysis.referencedTables()) {
            schema.findTable(t).ifPresent(td -> seen.add(td.id().qualifiedName()));
        }
        return new ArrayList<>(seen);
    }

    private static List<String> resolveRequiredParents(
            List<String> baseTables, SchemaModel schema, ProjectConfig config
    ) {
        Set<TableId> baseIds = new LinkedHashSet<>();
        Deque<TableId> queue = new ArrayDeque<>();
        for (String name : baseTables) {
            schema.findTable(name).ifPresent(td -> {
                if (baseIds.add(td.id())) queue.add(td.id());
            });
        }
        Set<TableId> visited = new LinkedHashSet<>(baseIds);
        List<String> parents = new ArrayList<>();
        while (!queue.isEmpty()) {
            TableDef cur = schema.findTable(queue.poll()).orElse(null);
            if (cur == null) continue;
            for (ForeignKeyDef fk : cur.foreignKeys()) {
                schema.findTable(fk.targetTable()).ifPresent(p -> {
                    if (visited.add(p.id())) {
                        queue.add(p.id());
                        if (!baseIds.contains(p.id())) parents.add(p.id().qualifiedName());
                    }
                });
            }
            config.findTableConfig(cur.id()).ifPresent(tc -> {
                for (TableConfig.PolymorphicForeignKeyConfig pfk : tc.getPolymorphicForeignKeys()) {
                    for (TableConfig.PolymorphicTarget pt : pfk.getTargets().values()) {
                        schema.findTable(pt.getTable()).ifPresent(p -> {
                            if (visited.add(p.id())) {
                                queue.add(p.id());
                                if (!baseIds.contains(p.id())) parents.add(p.id().qualifiedName());
                            }
                        });
                    }
                }
            });
        }
        return parents;
    }

    private static String findParentForChild(String childTable, List<ViewJoinEdge> joins, SchemaModel schema) {
        TableDef child = schema.findTable(childTable).orElse(null);
        if (child == null) return null;
        for (ViewJoinEdge edge : joins) {
            String other = childTable.equalsIgnoreCase(edge.rightTable()) ? edge.leftTable()
                    : (childTable.equalsIgnoreCase(edge.leftTable()) ? edge.rightTable() : null);
            if (other == null) continue;
            TableDef parent = schema.findTable(other).orElse(null);
            if (parent != null && hasFkTo(child, parent)) return parent.id().qualifiedName();
        }
        return null;
    }

    private static boolean hasFkTo(TableDef child, TableDef parent) {
        for (ForeignKeyDef fk : child.foreignKeys()) {
            if (fk.targetTable().equals(parent.id())) return true;
        }
        return false;
    }

    private static String canonicalTableName(String raw, SchemaModel schema) {
        return schema.findTable(raw).map(td -> td.id().qualifiedName()).orElse(null);
    }

    private static TableConfig getOrCreateTableConfig(ProjectConfig config, String tableKey) {
        for (Map.Entry<String, TableConfig> e : config.getTables().entrySet()) {
            if (e.getKey().equalsIgnoreCase(tableKey) && e.getValue() != null) return e.getValue();
        }
        TableConfig created = new TableConfig();
        config.getTables().put(tableKey, created);
        return created;
    }

    private static void ensureTablesGenerated(ProjectConfig cfg, List<String> base, List<String> parents) {
        for (String tbl : base) ensureTableNotSkipped(cfg, tbl);
        for (String tbl : parents) ensureTableNotSkipped(cfg, tbl);
    }

    private static void ensureTableNotSkipped(ProjectConfig cfg, String tbl) {
        TableConfig tc = getOrCreateTableConfig(cfg, tbl);
        if (tc.getMode() == TableMode.SKIP) tc.setMode(TableMode.GENERATE);
    }

    private static void ensureProjectTablesContain(ProjectConfig cfg, List<String> base, List<String> parents) {
        if (cfg.getProjectTables().isEmpty()) return;
        List<String> list = new ArrayList<>(cfg.getProjectTables());
        for (String tbl : base) addIgnoreCase(list, tbl);
        for (String tbl : parents) addIgnoreCase(list, tbl);
        cfg.setProjectTables(list);
    }

    private static void addIgnoreCase(List<String> list, String value) {
        if (list.stream().noneMatch(x -> x.equalsIgnoreCase(value))) list.add(value);
    }

    private static void putColumnCaseInsensitive(Map<String, ColumnRuleConfig> cols, String colName, ColumnRuleConfig rule) {
        String existingKey = null;
        for (String k : cols.keySet()) {
            if (k.equalsIgnoreCase(colName)) {
                existingKey = k;
                break;
            }
        }
        cols.put(existingKey != null ? existingKey : colName, rule);
    }

    private static void upsertScenario(TableConfig tc, TableConfig.ScenarioConfig sc) {
        List<TableConfig.ScenarioConfig> list = new ArrayList<>(tc.getScenarios());
        for (int i = 0; i < list.size(); i++) {
            if (sc.getName().equalsIgnoreCase(list.get(i).getName())) {
                list.set(i, sc);
                tc.setScenarios(list);
                return;
            }
        }
        list.addFirst(sc);
        tc.setScenarios(list);
    }

    private record ChildCardReq(String parentTable, int minPerParent) {}
}
