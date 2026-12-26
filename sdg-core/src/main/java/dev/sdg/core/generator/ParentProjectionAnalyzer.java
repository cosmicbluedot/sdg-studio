package dev.sdg.core.generator;

import dev.sdg.core.config.*;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.schema.TableId;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Static cross-table dependency &amp; projection analyzer executed once before row generation.
 * <p>
 * Computes two critical performance structures for 50–1,000+ table enterprise schemas:
 * <ol>
 *   <li><b>Minimal Parent Column Projection ({@code retainedColumnsByTable}):</b> scans all FKs,
 *       filtered/polymorphic FKs, {@code #parent['col']}, {@code #fk['colOrTable']['attr']},
 *       {@code parent.col}, {@code fk.col.attr}, cardinality rules, lifecycle chains, sibling splits,
 *       rollups, and cross-table invariants so only explicitly referenced columns are kept in memory.</li>
 *   <li><b>Pool Eviction Schedule ({@code lastConsumerIndexByParent}):</b> records the topological
 *       index of the final consumer of each parent pool so {@link SyntheticDataGenerator} immediately
 *       evicts parent pools from heap once their last child table finishes.</li>
 * </ol>
 */
final class ParentProjectionAnalyzer {

    private static final Pattern PARENT_BRACKET = Pattern.compile("#parent\\s*\\[\\s*['\"]([^'\"]+)['\"]\\s*]");
    private static final Pattern FK_BRACKET = Pattern.compile("#fk\\s*\\[\\s*['\"]([^'\"]+)['\"]\\s*]\\s*\\[\\s*['\"]([^'\"]+)['\"]\\s*]");
    private static final Pattern PARENT_DOT = Pattern.compile("(?i)^parent\\.([A-Za-z_][A-Za-z0-9_]*)$");
    private static final Pattern FK_DOT = Pattern.compile("(?i)^fk\\.([A-Za-z_][A-Za-z0-9_]*)\\.([A-Za-z_][A-Za-z0-9_]*)$");

    record ProjectionPlan(
            Map<TableId, Set<String>> retainedColumnsByTable,
            Map<TableId, Integer> lastConsumerIndexByParent,
            Map<TableId, TablePlan> tablePlansById,
            Map<TableId, Set<String>> multiHopPathsByTable
    ) {
        ProjectionPlan(
                Map<TableId, Set<String>> retainedColumnsByTable,
                Map<TableId, Integer> lastConsumerIndexByParent
        ) {
            this(retainedColumnsByTable, lastConsumerIndexByParent, Map.of(), Map.of());
        }

        Set<String> retainedColumns(TableId id) {
            return retainedColumnsByTable.getOrDefault(id, Set.of());
        }

        boolean shouldEvictAfterStep(TableId parentId, int completedStepIndex) {
            Integer lastIdx = lastConsumerIndexByParent.get(parentId);
            return lastIdx != null && lastIdx == completedStepIndex;
        }
    }

    private ParentProjectionAnalyzer() {}

    static ProjectionPlan analyze(GenerationPlan plan, ProjectConfig config) {
        Map<TableId, Set<String>> retained = new HashMap<>();
        Map<TableId, Integer> lastConsumer = new HashMap<>();
        Map<TableId, Set<String>> multiHopPaths = new HashMap<>();
        List<TablePlan> order = plan.insertOrder();
        Map<TableId, Integer> stepByTableId = new HashMap<>(order.size() * 2);
        Map<TableId, TablePlan> plansById = new HashMap<>(order.size() * 2);
        for (int i = 0; i < order.size(); i++) {
            TablePlan tp = order.get(i);
            stepByTableId.put(tp.table().id(), i);
            plansById.put(tp.table().id(), tp);
        }

        for (int idx = 0; idx < order.size(); idx++) {
            final int stepIdx = idx;
            TablePlan tp = order.get(stepIdx);
            TableDef table = tp.table();
            TableConfig tc = config.findTableConfig(table.id()).orElse(null);

            // 1. Physical / logical active & deferred foreign keys
            for (ForeignKeyDef fk : tp.activeForeignKeys()) {
                addRetained(retained, fk.targetTable(), fk.targetColumns());
                markConsumer(lastConsumer, fk.targetTable(), stepIdx);
            }
            for (ForeignKeyDef fk : tp.deferredForeignKeys()) {
                addRetained(retained, fk.targetTable(), fk.targetColumns());
                // Retain target pool only until both source & target tables complete so deferred
                // cycle updates can flush incrementally per component instead of holding until end-of-run.
                int targetStep = stepByTableId.getOrDefault(fk.targetTable(), Integer.MAX_VALUE);
                markConsumer(lastConsumer, fk.targetTable(), Math.max(stepIdx, targetStep));
            }

            if (tc == null) continue;

            ForeignKeyDef drivingFk = resolveDrivingFk(tp, tc);

            // 2. Filtered foreign keys
            for (TableConfig.FilteredForeignKeyConfig ffk : tc.getFilteredForeignKeys()) {
                tp.activeForeignKeys().stream()
                        .filter(fk -> matchesColumns(fk.sourceColumns(), ffk.getFkColumns()))
                        .findFirst()
                        .ifPresent(fk -> {
                            addRetained(retained, fk.targetTable(), List.of(ffk.getParentFilterColumn()));
                            markConsumer(lastConsumer, fk.targetTable(), stepIdx);
                        });
            }

            // 2b. Tenant-scoped / diamond-consistent ("same-owner") foreign keys (including m-hop dotted paths)
            for (ScopedForeignKeyConfig sfk : tc.getScopedForeignKeys()) {
                scanPathRef(sfk.getLocalColumn(), tp, drivingFk, retained, lastConsumer, stepIdx, plansById, multiHopPaths);
                tp.activeForeignKeys().stream()
                        .filter(fk -> matchesColumns(fk.sourceColumns(), sfk.getFkColumns()))
                        .findFirst()
                        .ifPresent(fk -> {
                            String match = sfk.getMatchColumn();
                            if (match != null && match.indexOf('.') >= 0) {
                                TablePlan targetTp = plansById.get(fk.targetTable());
                                scanMultiHopMatchOnTarget(targetTp, match, retained, lastConsumer, stepIdx, plansById);
                            } else {
                                addRetained(retained, fk.targetTable(), List.of(match));
                            }
                            markConsumer(lastConsumer, fk.targetTable(), stepIdx);
                        });
            }

            // 3. Polymorphic foreign keys (including tenant-scoped matchColumn/localColumn)
            for (TableConfig.PolymorphicForeignKeyConfig pfk : tc.getPolymorphicForeignKeys()) {
                scanPathRef(pfk.getLocalColumn(), tp, drivingFk, retained, lastConsumer, stepIdx, plansById, multiHopPaths);
                for (TableConfig.PolymorphicTarget pt : pfk.getTargets().values()) {
                    TableId ptId = TableId.parse(pt.getTable(), table.id().dataSource(), table.id().schema());
                    addRetained(retained, ptId, List.of(pt.getColumn()));
                    if (pfk.getMatchColumn() != null && !pfk.getMatchColumn().isBlank()) {
                        addRetained(retained, ptId, List.of(pfk.getMatchColumn()));
                    }
                    markConsumer(lastConsumer, ptId, stepIdx);
                }
            }

            // 4. Parent cardinality rules (#parent['col'])
            for (ParentCardinalityRuleConfig rule : tc.getParentCardinalityRules()) {
                scanExpression(rule.getWhen(), tp, drivingFk, retained, lastConsumer, stepIdx);
                for (ColumnRuleConfig ov : rule.getColumnOverrides().values()) {
                    scanColumnRule(ov, tp, drivingFk, retained, lastConsumer, stepIdx, plansById, multiHopPaths);
                }
            }

            // 5. Lifecycle chain (#parent['col'], anchorDateExpression, step when & overrides)
            LifecycleChainConfig lc = tc.getLifecycleChain();
            if (lc != null) {
                ForeignKeyDef lcFk = resolveDrivingFk(tp, lc.getParentTable(), tc.getParentTable());
                scanExpression(lc.getAnchorDateExpression(), tp, lcFk, retained, lastConsumer, stepIdx);
                for (LifecycleChainConfig.LifecycleStepConfig step : lc.getSteps()) {
                    scanExpression(step.getWhen(), tp, lcFk, retained, lastConsumer, stepIdx);
                    for (ColumnRuleConfig ov : step.getColumnOverrides().values()) {
                        scanColumnRule(ov, tp, lcFk, retained, lastConsumer, stepIdx, plansById, multiHopPaths);
                    }
                }
            }

            // 5b. Branching State Machine (#parent['col'], anchorDateExpression, transitions & state overrides)
            StateMachineConfig sm = tc.getStateMachine();
            if (sm != null) {
                ForeignKeyDef smFk = resolveDrivingFk(tp, sm.getParentTable(), tc.getParentTable());
                scanExpression(sm.getAnchorDateExpression(), tp, smFk, retained, lastConsumer, stepIdx);
                for (StateMachineConfig.StateConfig state : sm.getStates()) {
                    for (ColumnRuleConfig ov : state.getColumnOverrides().values()) {
                        scanColumnRule(ov, tp, smFk, retained, lastConsumer, stepIdx, plansById, multiHopPaths);
                    }
                    for (StateMachineConfig.TransitionConfig tr : state.getTransitions()) {
                        scanExpression(tr.getWhen(), tp, smFk, retained, lastConsumer, stepIdx);
                    }
                }
            }

            // 5c. Non-Overlapping Date Intervals (anchorDateExpression, maxEndDateExpression)
            for (NonOverlappingRangeConfig nr : tc.getNonOverlappingRanges()) {
                ForeignKeyDef nrFk = resolveDrivingFk(tp, nr.getParentTable(), tc.getParentTable());
                scanDateExprOrRef(nr.getAnchorDateExpression(), tp, nrFk, retained, lastConsumer, stepIdx, plansById, multiHopPaths);
                scanDateExprOrRef(nr.getMaxEndDateExpression(), tp, nrFk, retained, lastConsumer, stepIdx, plansById, multiHopPaths);
            }

            // 5d. Linked Columns (Conditional Gaussian / Student-t Copula parent conditioning & sibling consistency)
            for (LinkedColumnsConfig lcGroup : tc.getLinkedColumns()) {
                for (String pRef : lcGroup.effectiveParentColumns()) {
                    scanPathRef(pRef, tp, drivingFk, retained, lastConsumer, stepIdx, plansById, multiHopPaths);
                }
                if (lcGroup.getWithinParentConsistency() != null && lcGroup.getWithinParentConsistency() > 0.0
                        && drivingFk != null) {
                    addRetained(retained, drivingFk.targetTable(), drivingFk.targetColumns());
                    markConsumer(lastConsumer, drivingFk.targetTable(), stepIdx);
                }
            }

            // 5e. Correlated Nullability ("Blank Together")
            for (NullGroupConfig ng : tc.getNullGroups()) {
                scanExpression(ng.getWhen(), tp, drivingFk, retained, lastConsumer, stepIdx);
            }

            // 5f. Time-Series Drift (AR(1) / Random Walk per parent or partition)
            for (TimeSeriesDriftConfig ts : tc.getTimeSeriesDrifts()) {
                scanExpression(ts.getInitialExpression(), tp, drivingFk, retained, lastConsumer, stepIdx);
                if (ts.getPartitionBy() != null && !ts.getPartitionBy().isBlank()) {
                    scanPathRef(ts.getPartitionBy(), tp, drivingFk, retained, lastConsumer, stepIdx, plansById, multiHopPaths);
                } else if (drivingFk != null) {
                    addRetained(retained, drivingFk.targetTable(), drivingFk.targetColumns());
                    markConsumer(lastConsumer, drivingFk.targetTable(), stepIdx);
                }
            }

            // 5g. Joint Categorical Dependencies (CPT)
            for (CategoricalDependencyConfig cd : tc.getCategoricalDependencies()) {
                for (String given : cd.getGivenColumns()) {
                    scanPathRef(given, tp, drivingFk, retained, lastConsumer, stepIdx, plansById, multiHopPaths);
                }
            }

            // 6. Sibling splits (targetTotalExpression, when)
            for (SiblingSplitConfig split : tc.getSiblingSplits()) {
                ForeignKeyDef splitFk = resolveDrivingFk(tp, split.getParentTable(), tc.getParentTable());
                scanExpression(split.getWhen(), tp, splitFk, retained, lastConsumer, stepIdx);
                scanExpression(split.getTargetTotalExpression(), tp, splitFk, retained, lastConsumer, stepIdx);
            }

            // 6b. Running balance stateAccumulators
            for (LedgerAccumulatorConfig la : tc.getStateAccumulators()) {
                ForeignKeyDef laFk = resolveDrivingFk(tp, la.getParentTable(), tc.getParentTable());
                scanExpression(la.getInitialBalanceExpression(), tp, laFk, retained, lastConsumer, stepIdx);
                scanExpression(la.getMinBalanceExpression(), tp, laFk, retained, lastConsumer, stepIdx);
                scanExpression(la.getMaxBalanceExpression(), tp, laFk, retained, lastConsumer, stepIdx);
                for (String pc : la.getPartitionColumns()) {
                    scanPathRef(pc, tp, laFk, retained, lastConsumer, stepIdx, plansById, multiHopPaths);
                }
            }

            // 7. Row invariants
            for (RowInvariantConfig ri : tc.getRowInvariants()) {
                scanExpression(ri.getExpression(), tp, drivingFk, retained, lastConsumer, stepIdx);
            }

            // 8. SCD2 parent-anchored startDate
            if (tc.getScd2() != null) {
                scanExpression(tc.getScd2().getStartDate(), tp, drivingFk, retained, lastConsumer, stepIdx);
            }

            // 9. Column rules (including templates & nested CONDITIONAL branches)
            for (ColumnDef col : table.columns()) {
                config.resolveColumnRule(table.id(), col.name()).ifPresent(rule ->
                        scanColumnRule(rule, tp, drivingFk, retained, lastConsumer, stepIdx, plansById, multiHopPaths));
            }
            for (TableConfig.ScenarioConfig sc : tc.getScenarios()) {
                for (ColumnRuleConfig ov : sc.getColumnOverrides().values()) {
                    scanColumnRule(ov, tp, drivingFk, retained, lastConsumer, stepIdx, plansById, multiHopPaths);
                }
            }
        }

        // 10. Project-level cross-table invariants (ensure parent PK/FK/referenced cols are retained)
        if (!config.getInvariants().isEmpty()) {
            Map<String, TablePlan> planByName = new HashMap<>(order.size() * 4);
            Map<TableId, Integer> stepIndexByTableId = new HashMap<>(order.size() * 2);
            for (int i = 0; i < order.size(); i++) {
                TablePlan tp = order.get(i);
                TableId id = tp.table().id();
                stepIndexByTableId.put(id, i);
                planByName.putIfAbsent(id.qualifiedName().toUpperCase(Locale.ROOT), tp);
                planByName.putIfAbsent(id.sqlName().toUpperCase(Locale.ROOT), tp);
                planByName.putIfAbsent(id.name().toUpperCase(Locale.ROOT), tp);
            }
            for (BusinessInvariantConfig inv : config.getInvariants()) {
                if (inv.getType() == BusinessInvariantConfig.InvariantType.PARENT_CHILD_CARDINALITY
                        || inv.getType() == BusinessInvariantConfig.InvariantType.SIBLING_SUM) {
                    TablePlan parentTp = lookupPlan(planByName, inv.getTable());
                    if (parentTp != null) {
                        addRetained(retained, parentTp.table().id(), parentTp.table().primaryKeyColumns());
                        extractBracketRefs(inv.getWhen()).forEach(c ->
                                addRetained(retained, parentTp.table().id(), List.of(c)));
                        extractBracketRefs(inv.getExpectedTotalExpression()).forEach(c ->
                                addRetained(retained, parentTp.table().id(), List.of(c)));
                    }
                } else if (inv.getType() == BusinessInvariantConfig.InvariantType.SCOPED_FK
                        && inv.getMatchColumn() != null && !inv.getMatchColumn().isBlank()) {
                    TablePlan childTp = lookupPlan(planByName, inv.getTable());
                    if (childTp != null) {
                        Integer childIdx = stepIndexByTableId.get(childTp.table().id());
                        childTp.activeForeignKeys().stream()
                                .filter(fk -> inv.getFkColumns().isEmpty()
                                        || matchesColumns(fk.sourceColumns(), inv.getFkColumns()))
                                .findFirst()
                                .ifPresent(fk -> {
                                    addRetained(retained, fk.targetTable(), List.of(inv.getMatchColumn()));
                                    if (childIdx != null && childIdx >= 0) {
                                        markConsumer(lastConsumer, fk.targetTable(), childIdx);
                                    }
                                });
                    }
                }
            }
        }

        return new ProjectionPlan(retained, lastConsumer, Map.copyOf(plansById), Map.copyOf(multiHopPaths));
    }

    static ForeignKeyDef resolveDrivingFk(TablePlan tp, TableConfig tc) {
        String preferred = tc != null ? tc.getParentTable() : null;
        String fallback = null;
        if (tc != null) {
            if (tc.getLifecycleChain() != null && tc.getLifecycleChain().getParentTable() != null) {
                fallback = tc.getLifecycleChain().getParentTable();
            } else if (tc.getStateMachine() != null && tc.getStateMachine().getParentTable() != null) {
                fallback = tc.getStateMachine().getParentTable();
            }
        }
        return resolveDrivingFk(tp, preferred, fallback);
    }

    static ForeignKeyDef resolveDrivingFk(TablePlan tp, String preferredParent, String fallbackParent) {
        if (tp.activeForeignKeys().isEmpty()) return null;
        String wantedName = (preferredParent != null && !preferredParent.isBlank()) ? preferredParent : fallbackParent;
        if (wantedName != null && !wantedName.isBlank()) {
            TableId wanted = TableId.parse(wantedName, tp.table().id().dataSource(), tp.table().id().schema());
            for (ForeignKeyDef fk : tp.activeForeignKeys()) {
                if (fk.targetTable().equals(wanted)
                        || fk.targetTable().qualifiedName().equalsIgnoreCase(wantedName)
                        || fk.targetTable().sqlName().equalsIgnoreCase(wantedName)
                        || fk.targetTable().name().equalsIgnoreCase(wantedName)) {
                    return fk;
                }
            }
        }
        return tp.activeForeignKeys().getFirst();
    }

    private static void scanColumnRule(
            ColumnRuleConfig rule,
            TablePlan tp,
            ForeignKeyDef drivingFk,
            Map<TableId, Set<String>> retained,
            Map<TableId, Integer> lastConsumer,
            int consumerIdx,
            Map<TableId, TablePlan> plansById,
            Map<TableId, Set<String>> multiHopPaths
    ) {
        if (rule == null) return;
        scanExpression(rule.getWhen(), tp, drivingFk, retained, lastConsumer, consumerIdx);
        scanExpression(rule.getExpression(), tp, drivingFk, retained, lastConsumer, consumerIdx);
        scanDateExprOrRef(rule.getStartDate(), tp, drivingFk, retained, lastConsumer, consumerIdx, plansById, multiHopPaths);
        scanDateExprOrRef(rule.getEndDate(), tp, drivingFk, retained, lastConsumer, consumerIdx, plansById, multiHopPaths);
        scanPathRef(rule.getAfterColumn(), tp, drivingFk, retained, lastConsumer, consumerIdx, plansById, multiHopPaths);
        scanColumnRule(rule.getThenRule(), tp, drivingFk, retained, lastConsumer, consumerIdx, plansById, multiHopPaths);
        if (rule.getCases() != null) {
            for (ColumnRuleConfig.ConditionalBranch br : rule.getCases()) {
                if (br == null) continue;
                scanExpression(br.getWhen(), tp, drivingFk, retained, lastConsumer, consumerIdx);
                scanColumnRule(br.getThenRule(), tp, drivingFk, retained, lastConsumer, consumerIdx, plansById, multiHopPaths);
            }
        }
        scanColumnRule(rule.getElseRule(), tp, drivingFk, retained, lastConsumer, consumerIdx, plansById, multiHopPaths);
        if (rule.getVariants() != null) {
            for (ColumnRuleConfig.WeightedVariant v : rule.getVariants()) {
                if (v != null) {
                    scanColumnRule(v.getRule(), tp, drivingFk, retained, lastConsumer, consumerIdx, plansById, multiHopPaths);
                }
            }
        }
    }

    private static void scanDateExprOrRef(
            String expr,
            TablePlan tp,
            ForeignKeyDef drivingFk,
            Map<TableId, Set<String>> retained,
            Map<TableId, Integer> lastConsumer,
            int consumerIdx,
            Map<TableId, TablePlan> plansById,
            Map<TableId, Set<String>> multiHopPaths
    ) {
        if (expr == null || expr.isBlank()) return;
        String trimmed = expr.trim();
        if (trimmed.toLowerCase(Locale.ROOT).startsWith("coalesce(") && trimmed.endsWith(")")) {
            for (String arg : DynamicDateParser.splitCoalesceArgs(trimmed)) {
                scanDateExprOrRef(arg, tp, drivingFk, retained, lastConsumer, consumerIdx, plansById, multiHopPaths);
            }
            return;
        }
        scanPathRef(trimmed, tp, drivingFk, retained, lastConsumer, consumerIdx, plansById, multiHopPaths);
    }

    private static void scanExpression(
            String expr,
            TablePlan tp,
            ForeignKeyDef drivingFk,
            Map<TableId, Set<String>> retained,
            Map<TableId, Integer> lastConsumer,
            int consumerIdx
    ) {
        if (expr == null || expr.isBlank()) return;
        Matcher pm = PARENT_BRACKET.matcher(expr);
        while (pm.find()) {
            if (drivingFk != null) {
                addRetained(retained, drivingFk.targetTable(), List.of(pm.group(1)));
                markConsumer(lastConsumer, drivingFk.targetTable(), consumerIdx);
            }
        }
        Matcher fm = FK_BRACKET.matcher(expr);
        while (fm.find()) {
            String fkKey = fm.group(1);
            String col = fm.group(2);
            resolveFkTargetByKey(tp, fkKey).ifPresent(targetId -> {
                addRetained(retained, targetId, List.of(col));
                markConsumer(lastConsumer, targetId, consumerIdx);
            });
        }
    }

    private static void scanPathRef(
            String path,
            TablePlan tp,
            ForeignKeyDef drivingFk,
            Map<TableId, Set<String>> retained,
            Map<TableId, Integer> lastConsumer,
            int consumerIdx,
            Map<TableId, TablePlan> plansById,
            Map<TableId, Set<String>> multiHopPaths
    ) {
        if (path == null || path.isBlank()) return;
        String trimmed = path.trim();
        Matcher pd = PARENT_DOT.matcher(trimmed);
        if (pd.matches() && drivingFk != null) {
            addRetained(retained, drivingFk.targetTable(), List.of(pd.group(1)));
            markConsumer(lastConsumer, drivingFk.targetTable(), consumerIdx);
            return;
        }
        Matcher fd = FK_DOT.matcher(trimmed);
        if (fd.matches()) {
            resolveFkTargetByKey(tp, fd.group(1)).ifPresent(targetId -> {
                addRetained(retained, targetId, List.of(fd.group(2)));
                markConsumer(lastConsumer, targetId, consumerIdx);
            });
            return;
        }
        MultiHopPathResolver.ParsedChain chain = MultiHopPathResolver.parseChain(tp, drivingFk, trimmed, plansById);
        if (chain != null && chain.hops().size() >= 2) {
            retainChain(chain, retained, lastConsumer, consumerIdx);
            multiHopPaths.computeIfAbsent(tp.table().id(), _ -> new LinkedHashSet<>()).add(trimmed);
            return;
        }
        scanExpression(trimmed, tp, drivingFk, retained, lastConsumer, consumerIdx);
    }

    private static void scanMultiHopMatchOnTarget(
            TablePlan targetTp,
            String matchPath,
            Map<TableId, Set<String>> retained,
            Map<TableId, Integer> lastConsumer,
            int consumerIdx,
            Map<TableId, TablePlan> plansById
    ) {
        if (targetTp == null || matchPath == null) return;
        MultiHopPathResolver.ParsedChain chain = MultiHopPathResolver.parseChain(targetTp, null, matchPath, plansById);
        if (chain == null || chain.hops().isEmpty()) return;
        addRetained(retained, targetTp.table().id(), chain.hops().getFirst().fk().sourceColumns());
        retainChain(chain, retained, lastConsumer, consumerIdx);
    }

    private static void retainChain(
            MultiHopPathResolver.ParsedChain chain,
            Map<TableId, Set<String>> retained,
            Map<TableId, Integer> lastConsumer,
            int consumerIdx
    ) {
        List<MultiHopPathResolver.HopStep> hops = chain.hops();
        for (int i = 0; i < hops.size(); i++) {
            MultiHopPathResolver.HopStep hop = hops.get(i);
            addRetained(retained, hop.targetTable(), hop.fk().targetColumns());
            if (i + 1 < hops.size()) {
                addRetained(retained, hop.targetTable(), hops.get(i + 1).fk().sourceColumns());
            } else {
                addRetained(retained, hop.targetTable(), List.of(chain.terminalAttr()));
            }
            markConsumer(lastConsumer, hop.targetTable(), consumerIdx);
        }
    }

    private static Optional<TableId> resolveFkTargetByKey(TablePlan tp, String fkKey) {
        for (ForeignKeyDef fk : tp.activeForeignKeys()) {
            for (String srcCol : fk.sourceColumns()) {
                if (srcCol.equalsIgnoreCase(fkKey)) return Optional.of(fk.targetTable());
            }
            if (fk.targetTable().name().equalsIgnoreCase(fkKey)
                    || fk.targetTable().sqlName().equalsIgnoreCase(fkKey)
                    || fk.targetTable().qualifiedName().equalsIgnoreCase(fkKey)) {
                return Optional.of(fk.targetTable());
            }
        }
        return Optional.empty();
    }

    private static List<String> extractBracketRefs(String expr) {
        if (expr == null || expr.isBlank()) return List.of();
        List<String> cols = new ArrayList<>();
        Matcher pm = PARENT_BRACKET.matcher(expr);
        while (pm.find()) cols.add(pm.group(1));
        return cols;
    }

    private static TablePlan lookupPlan(Map<String, TablePlan> planByName, String name) {
        if (name == null || name.isBlank()) return null;
        return planByName.get(name.trim().toUpperCase(Locale.ROOT));
    }

    private static void addRetained(Map<TableId, Set<String>> retained, TableId id, Collection<String> cols) {
        if (id == null || cols == null || cols.isEmpty()) return;
        Set<String> set = retained.computeIfAbsent(id, _ -> new LinkedHashSet<>());
        for (String c : cols) {
            if (c != null && !c.isBlank()) set.add(c);
        }
    }

    private static void markConsumer(Map<TableId, Integer> lastConsumer, TableId parentId, int consumerIdx) {
        lastConsumer.merge(parentId, consumerIdx, Math::max);
    }

    private static boolean matchesColumns(List<String> a, List<String> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            if (!a.get(i).equalsIgnoreCase(b.get(i))) return false;
        }
        return true;
    }
}
