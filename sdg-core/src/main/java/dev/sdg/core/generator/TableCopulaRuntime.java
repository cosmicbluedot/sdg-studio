package dev.sdg.core.generator;

import dev.sdg.core.config.*;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.*;
import dev.sdg.core.stats.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.*;
import java.util.random.RandomGenerator;

/**
 * Runtime compiler &amp; per-row executor binding {@link LinkedColumnsConfig} rules and
 * single-column statistical curves on a single table to {@link ConditionalGaussianCopula}
 * and {@link StatisticalFidelityMonitor}.
 */
final class TableCopulaRuntime {

    private record CompiledChild(
            ColumnDef column,
            ColumnRuleConfig rule,
            double min,
            double max,
            boolean isTemporal,
            boolean isTimestamp,
            SeasonalTemporalDistribution seasonal,
            boolean skipCopulaAssignment
    ) {}

    private record CompiledCopula(
            ConditionalGaussianCopula copula,
            List<CompiledChild> children,
            List<String> parentRefs,
            ForeignKeyDef drivingFk,
            int drivingFkIndex,
            ParentRowPool drivingParentPool,
            int groupIndex,
            List<LinkedColumnsConfig.OrderConstraint> orderConstraints
    ) {}

    private record CompiledRelDateLag(
            String colName,
            String afterRef,
            boolean isParentRef,
            StatisticalFidelityMonitor.DayLagHandle handle
    ) {}

    private final String tableName;
    private final List<CompiledCopula> copulas;
    private final Set<String> trackedLocalColsLower;
    private final Set<String> trackedParentRefs;
    private final List<CompiledRelDateLag> relDateLags;
    private final Map<String, ConditionalGaussianCopula.MarginalAdapter> explicitMarginalsLower;
    private final int[] trackedNumericIndices;
    private final String[] trackedNumericColsLower;
    private final int[] trackedCatSeasIndices;
    private final String[] trackedCatSeasNames;
    private final Map<String, Object> reusableCatSeasMap;
    private final boolean monitorTracksTable;

    private TableCopulaRuntime(
            String tableName,
            List<CompiledCopula> copulas,
            Set<String> trackedLocalColsLower,
            Set<String> trackedParentRefs,
            List<CompiledRelDateLag> relDateLags,
            Map<String, ConditionalGaussianCopula.MarginalAdapter> explicitMarginalsLower,
            int[] trackedNumericIndices,
            String[] trackedNumericColsLower,
            int[] trackedCatSeasIndices,
            String[] trackedCatSeasNames,
            boolean monitorTracksTable
    ) {
        this.tableName = tableName;
        this.copulas = copulas;
        this.trackedLocalColsLower = trackedLocalColsLower;
        this.trackedParentRefs = trackedParentRefs;
        this.relDateLags = relDateLags;
        this.explicitMarginalsLower = explicitMarginalsLower;
        this.trackedNumericIndices = trackedNumericIndices;
        this.trackedNumericColsLower = trackedNumericColsLower;
        this.trackedCatSeasIndices = trackedCatSeasIndices;
        this.trackedCatSeasNames = trackedCatSeasNames;
        this.reusableCatSeasMap = trackedCatSeasNames.length > 0 ? LinkedHashMap.newLinkedHashMap(trackedCatSeasNames.length) : null;
        this.monitorTracksTable = monitorTracksTable;
    }

    static TableCopulaRuntime build(
            TablePlan tp,
            TableConfig tc,
            ProjectConfig config,
            LocalDateTime refTime,
            Map<TableId, List<Map<String, Object>>> parentPools,
            Map<TableId, Map<String, ConditionalGaussianCopula.MarginalAdapter>> marginalsByTable,
            StatisticalFidelityMonitor monitor
    ) {
        return build(tp, tc, config, refTime, parentPools, marginalsByTable, monitor, HolidayCalendarBitset.EMPTY);
    }

    static TableCopulaRuntime build(
            TablePlan tp,
            TableConfig tc,
            ProjectConfig config,
            LocalDateTime refTime,
            Map<TableId, List<Map<String, Object>>> parentPools,
            Map<TableId, Map<String, ConditionalGaussianCopula.MarginalAdapter>> marginalsByTable,
            StatisticalFidelityMonitor monitor,
            HolidayCalendarBitset holidayCalendar
    ) {
        TableDef table = tp.table();
        String tableName = table.id().qualifiedName();
        LocalDate refDate = refTime.toLocalDate();
        Set<String> hardOwnedUpper = TableCopulaMetadataHelper.collectHardOwnedUpper(tc);
        Set<String> overrideOwnedUpper = TableCopulaMetadataHelper.collectOverrideOwnedUpper(tc);

        Map<String, ConditionalGaussianCopula.MarginalAdapter> ownMarginals = new HashMap<>();
        Set<String> trackedLocalLower = new HashSet<>();
        Set<String> trackedParentRefs = new LinkedHashSet<>();
        List<CompiledRelDateLag> relDateLags = new ArrayList<>();
        List<String> trackedCatSeasColNames = new ArrayList<>();

        // 1. Register explicit single-column statistical curves, CODE_SETs, and seasonal dates for fidelity monitoring
        for (ColumnDef col : table.generatableColumns()) {
            ColumnRuleConfig rule = config.resolveColumnRule(table.id(), col.name()).orElse(null);
            if (rule == null) continue;
            String colUpper = col.name().toUpperCase(Locale.ROOT);
            boolean canTrackFidelity = !hardOwnedUpper.contains(colUpper) && !overrideOwnedUpper.contains(colUpper);

            if (rule.getType() == GeneratorType.CODE_SET && canTrackFidelity
                    && rule.getValues() != null && rule.getValues().size() >= 2) {
                Map<String, Double> weights = new LinkedHashMap<>();
                for (ColumnRuleConfig.WeightedValue wv : rule.getValues()) {
                    if (wv != null && wv.getValue() != null && wv.getWeight() > 0) {
                        weights.merge(wv.getValue(), (double) wv.getWeight(), Double::sum);
                    }
                }
                if (weights.size() >= 2) {
                    monitor.registerCategorical(tableName, col.name(), weights);
                    trackedCatSeasColNames.add(col.name());
                }
                continue;
            }
            if (rule.getType() == GeneratorType.RELATIVE_DATE && canTrackFidelity
                    && !Boolean.TRUE.equals(rule.getBusinessDaysOnly())
                    && rule.getAfterColumn() != null && !rule.getAfterColumn().isBlank()
                    && DistributionFactory.isTemporalType(col.logicalType())) {
                String d = DistributionFactory.normalizeName(rule.getDistribution());
                int minD = rule.getMinDays() != null ? rule.getMinDays() : 1;
                int maxD = rule.getMaxDays() != null ? Math.max(minD, rule.getMaxDays()) : minD + 30;
                if (!"UNIFORM".equals(d) && minD < maxD) {
                    String after = rule.getAfterColumn().trim();
                    boolean isParent = after.toLowerCase(Locale.ROOT).startsWith("parent.")
                            || after.toLowerCase(Locale.ROOT).startsWith("fk.");
                    StatisticalFidelityMonitor.DayLagHandle h = monitor.registerDayLag(
                            tableName, col.name() + " (after " + after + ")", minD, maxD, d,
                            rule.getMedian() != null ? rule.getMedian().doubleValue() : null,
                            rule.getP90() != null ? rule.getP90().doubleValue() : null);
                    relDateLags.add(new CompiledRelDateLag(col.name(), after, isParent, h));
                }
                continue;
            }
            if (rule.getType() != GeneratorType.RANGE) continue;
            if (DistributionFactory.isNumericType(col.logicalType())) {
                double[] bounds = DistributionFactory.resolveEffectiveNumericBounds(table, col, rule);
                UnivariateDistribution dist = DistributionFactory.fromRule(rule, bounds[0], bounds[1]);
                ownMarginals.put(col.name().toLowerCase(Locale.ROOT), ConditionalGaussianCopula.ofDistribution(dist));
                if (DistributionFactory.isStatisticalNumericCurve(rule) && canTrackFidelity) {
                    monitor.registerColumn(tableName, col.name(), dist);
                    trackedLocalLower.add(col.name().toLowerCase(Locale.ROOT));
                }
            } else if (DistributionFactory.isTemporalType(col.logicalType())) {
                TableCopulaMetadataHelper.TemporalInfo ti = TableCopulaMetadataHelper.resolveTemporal(rule, refDate, holidayCalendar);
                if (ti != null) {
                    ownMarginals.put(col.name().toLowerCase(Locale.ROOT), ti.adapter());
                    boolean hasStaticBounds = (rule.getStartDate() == null || !rule.getStartDate().contains("#"))
                            && (rule.getEndDate() == null || !rule.getEndDate().contains("#"));
                    if (canTrackFidelity && hasStaticBounds && ti.endEpoch() > ti.startEpoch()) {
                        String d = DistributionFactory.normalizeName(rule.getDistribution());
                        if ("SEASONAL".equals(d) && ti.seasonal() != null) {
                            List<UnivariateDistribution.CurvePoint> pts = ti.seasonal().previewBuckets(12);
                            double[] probs = new double[pts.size()];
                            for (int i = 0; i < pts.size(); i++) probs[i] = pts.get(i).density();
                            monitor.registerSeasonal(tableName, col.name(), "SEASONAL",
                                    Math.round(ti.startEpoch()), Math.round(ti.endEpoch()), probs);
                            trackedCatSeasColNames.add(col.name());
                        } else if ("RECENT_WEIGHTED".equals(d)) {
                            double[] probs = new double[12];
                            for (int i = 0; i < 12; i++) {
                                double loF = i == 0 ? 0.0 : Math.exp(-3.5 * (1.0 - i / 12.0));
                                double hiF = Math.exp(-3.5 * (1.0 - (i + 1.0) / 12.0));
                                probs[i] = Math.max(0.0, hiF - loF);
                            }
                            monitor.registerSeasonal(tableName, col.name(), "RECENT_WEIGHTED",
                                    Math.round(ti.startEpoch()), Math.round(ti.endEpoch()), probs);
                            trackedCatSeasColNames.add(col.name());
                        }
                    }
                }
            }
        }

        // 2. Compile LinkedColumnsConfig groups into ConditionalGaussianCopula instances
        List<CompiledCopula> compiled = new ArrayList<>();
        ForeignKeyDef drivingFk = ParentProjectionAnalyzer.resolveDrivingFk(tp, tc);
        int drivingFkIdx = drivingFk != null ? tp.activeForeignKeys().indexOf(drivingFk) : -1;
        ParentRowPool drivingParentPool = (drivingFk != null
                && parentPools.get(drivingFk.targetTable()) instanceof ParentRowPool prp) ? prp : null;
        List<LinkedColumnsConfig> groups = tc != null ? tc.getLinkedColumns() : List.of();

        for (int gi = 0; gi < groups.size(); gi++) {
            LinkedColumnsConfig g = groups.get(gi);
            String ruleLabel = (g.getName() != null && !g.getName().isBlank()) ? g.getName() : "Linked #" + (gi + 1);

            List<String> childNames = new ArrayList<>();
            List<ConditionalGaussianCopula.MarginalAdapter> childAdapters = new ArrayList<>();
            List<ConditionalGaussianCopula.ChildBounds> childBounds = new ArrayList<>();
            List<CompiledChild> compiledChildren = new ArrayList<>();

            for (String rawCol : g.getColumns()) {
                ColumnDef col = table.findColumn(rawCol).orElse(null);
                if (col == null || !DistributionFactory.isCopulaEligible(col.logicalType())) continue;
                ColumnRuleConfig rule = config.resolveColumnRule(table.id(), col.name()).orElse(null);
                boolean hardOwned = hardOwnedUpper.contains(col.name().toUpperCase(Locale.ROOT))
                        || (rule != null && (rule.getType() == GeneratorType.COMPUTED
                        || rule.getType() == GeneratorType.CONSTANT
                        || rule.getType() == GeneratorType.SEQUENCE));

                if (DistributionFactory.isTemporalType(col.logicalType())) {
                    TableCopulaMetadataHelper.TemporalInfo ti = TableCopulaMetadataHelper.resolveTemporal(rule, refDate, holidayCalendar);
                    if (ti == null) continue;
                    childNames.add(col.name());
                    childAdapters.add(ti.adapter());
                    childBounds.add(TableCopulaMetadataHelper.buildChildBounds(col, rule, ti.startEpoch(), ti.endEpoch()));
                    compiledChildren.add(new CompiledChild(
                            col, rule, ti.startEpoch(), ti.endEpoch(),
                            true, col.logicalType() == LogicalType.TIMESTAMP, ti.seasonal(), hardOwned));
                } else {
                    double[] bounds = DistributionFactory.resolveEffectiveNumericBounds(table, col, rule);
                    UnivariateDistribution dist = DistributionFactory.fromRule(rule, bounds[0], bounds[1]);
                    childNames.add(col.name());
                    childAdapters.add(ConditionalGaussianCopula.ofDistribution(dist));
                    childBounds.add(TableCopulaMetadataHelper.buildChildBounds(col, rule, bounds[0], bounds[1]));
                    compiledChildren.add(new CompiledChild(
                            col, rule, bounds[0], bounds[1], false, false, null, hardOwned));
                }
                trackedLocalLower.add(col.name().toLowerCase(Locale.ROOT));
            }
            if (childNames.isEmpty()) continue;

            List<LinkedColumnsConfig.OrderConstraint> orderConstraints =
                    TableCopulaMetadataHelper.resolveOrderConstraints(table, childNames, g.getOrderConstraints());
            List<String> parentRefs = g.effectiveParentColumns();
            List<ConditionalGaussianCopula.MarginalAdapter> parentAdapters = new ArrayList<>(parentRefs.size());
            for (String pRef : parentRefs) {
                ConditionalGaussianCopula.MarginalAdapter adapter =
                        TableCopulaMetadataHelper.resolveParentMarginal(tp, drivingFk, pRef, parentPools, marginalsByTable);
                parentAdapters.add(adapter);
                trackedParentRefs.add(pRef);
            }

            List<String> orderedVars = new ArrayList<>(childNames.size() + parentRefs.size());
            orderedVars.addAll(childNames);
            orderedVars.addAll(parentRefs);
            double[][] rawMatrix = ConditionalGaussianCopula.buildRawMatrix(orderedVars, g.getCorrelations());
            double rho = g.getWithinParentConsistency() != null ? g.getWithinParentConsistency() : 0.0;

            ConditionalGaussianCopula copula = new ConditionalGaussianCopula(
                    childNames, childAdapters, parentRefs, parentAdapters, rawMatrix, rho,
                    g.getTailDegreesOfFreedom(), orderConstraints, childBounds);
            compiled.add(new CompiledCopula(
                    copula, compiledChildren, parentRefs, drivingFk, drivingFkIdx,
                    drivingParentPool, gi, orderConstraints));

            for (LinkedColumnsConfig.CorrelationPair pair : g.getCorrelations()) {
                if (pair == null || pair.getColumnA() == null || pair.getColumnB() == null) continue;
                monitor.registerCorrelationPair(tableName, ruleLabel, pair.getColumnA(), pair.getColumnB(),
                        pair.getR(), g.getTailDegreesOfFreedom());
            }
        }

        TableColumnLayout layout = TableColumnLayout.forTable(table);
        int[] numIndices = new int[trackedLocalLower.size()];
        String[] numLowers = new String[trackedLocalLower.size()];
        int numCount = 0;
        for (String lower : trackedLocalLower) {
            int idx = layout.indexOf(lower);
            if (idx >= 0) {
                numIndices[numCount] = idx;
                numLowers[numCount] = lower;
                numCount++;
            }
        }
        int[] catIndices = new int[trackedCatSeasColNames.size()];
        String[] catNames = new String[trackedCatSeasColNames.size()];
        int catCount = 0;
        for (String colName : trackedCatSeasColNames) {
            int idx = layout.indexOf(colName);
            if (idx >= 0) {
                catIndices[catCount] = idx;
                catNames[catCount] = colName;
                catCount++;
            }
        }
        return new TableCopulaRuntime(tableName, compiled, trackedLocalLower, trackedParentRefs,
                List.copyOf(relDateLags), ownMarginals,
                Arrays.copyOf(numIndices, numCount), Arrays.copyOf(numLowers, numCount),
                Arrays.copyOf(catIndices, catCount), Arrays.copyOf(catNames, catCount),
                monitor != null && monitor.tracksTable(tableName));
    }

    Map<String, ConditionalGaussianCopula.MarginalAdapter> explicitMarginals() {
        return explicitMarginalsLower;
    }

    boolean hasCopulas() {
        return !copulas.isEmpty();
    }

    void populateRow(
            Map<String, Object> rowValues,
            ParentContext parentCtx,
            RowAssignmentPlanner.RowAssignment assignment,
            TableConfig.ScenarioConfig activeScenario,
            ExclusiveGroupEnforcer.Selection xorSelection,
            Set<String> fkBoundCols,
            long tableSeed,
            RandomGenerator rng
    ) {
        populateRow(rowValues, parentCtx, assignment, activeScenario, xorSelection, fkBoundCols, tableSeed, rng, null);
    }

    void populateRow(
            Map<String, Object> rowValues,
            ParentContext parentCtx,
            RowAssignmentPlanner.RowAssignment assignment,
            TableConfig.ScenarioConfig activeScenario,
            ExclusiveGroupEnforcer.Selection xorSelection,
            Set<String> fkBoundCols,
            long tableSeed,
            RandomGenerator rng,
            int[] pickedParentOrdinals
    ) {
        if (copulas.isEmpty()) return;
        CounterRng counterRng = (rng instanceof CounterRng cr) ? cr : null;
        for (CompiledCopula cc : copulas) {
            Double[] observed = null;
            if (!cc.parentRefs().isEmpty() && parentCtx != null && !parentCtx.isEmpty()) {
                observed = new Double[cc.parentRefs().size()];
                for (int i = 0; i < cc.parentRefs().size(); i++) {
                    Object raw = parentCtx.resolvePath(cc.parentRefs().get(i));
                    double num = StatisticalFidelityMonitor.toNumeric(raw);
                    observed[i] = Double.isFinite(num) ? num : null;
                }
            }
            Long parentEntitySeed = computeParentEntitySeed(cc, parentCtx, assignment, pickedParentOrdinals, tableSeed);
            double[] sampled = counterRng != null
                    ? cc.copula().sampleRow(observed, parentEntitySeed, counterRng)
                    : cc.copula().sampleRow(observed, parentEntitySeed, rng);

            for (int i = 0; i < cc.children().size(); i++) {
                CompiledChild ch = cc.children().get(i);
                ColumnDef col = ch.column();
                if (ch.skipCopulaAssignment()
                        || rowValues.containsKey(col.name())
                        || fkBoundCols.contains(col.name().toUpperCase(Locale.ROOT))
                        || hasOverride(assignment, activeScenario, col.name())) {
                    continue;
                }
                boolean forceNonNull = xorSelection.isRequiredNonNull(col.name());
                double nullRate = (!forceNonNull && col.nullable() && ch.rule() != null && ch.rule().getNullRate() != null)
                        ? Math.clamp(ch.rule().getNullRate(), 0.0, 1.0)
                        : 0.0;
                if (nullRate > 0.0 && rng.nextDouble() < nullRate) {
                    rowValues.put(col.name(), null);
                    continue;
                }
                rowValues.put(col.name(), toTypedValue(ch, sampled[i], rng));
            }
            if (!cc.orderConstraints().isEmpty()) {
                for (LinkedColumnsConfig.OrderConstraint oc : cc.orderConstraints()) {
                    Object loV = rowValues.get(oc.getLowerColumn());
                    Object hiV = rowValues.get(oc.getUpperColumn());
                    if (loV instanceof LocalDateTime loDt && hiV instanceof LocalDateTime hiDt) {
                        if (oc.isStrict() && !loDt.isBefore(hiDt)) {
                            rowValues.put(oc.getUpperColumn(), loDt.plusSeconds(1));
                        } else if (!oc.isStrict() && loDt.isAfter(hiDt)) {
                            rowValues.put(oc.getUpperColumn(), loDt);
                        }
                    }
                }
            }
        }
    }

    void recordRowForFidelity(Map<String, Object> rowValues, ParentContext parentCtx, StatisticalFidelityMonitor monitor) {
        if (!relDateLags.isEmpty()) {
            for (CompiledRelDateLag rl : relDateLags) {
                LocalDate target = toLocalDate(rowValues.get(rl.colName()));
                if (target == null) continue;
                Object baseRaw = rl.isParentRef()
                        ? (parentCtx != null ? parentCtx.resolvePath(rl.afterRef()) : null)
                        : CaseInsensitiveRowView.getCI(rowValues, rl.afterRef());
                LocalDate base = toLocalDate(baseRaw);
                if (base != null) {
                    rl.handle().record((int) java.time.temporal.ChronoUnit.DAYS.between(base, target));
                }
            }
        }
        if (!monitorTracksTable) return;
        if (copulas.isEmpty() && trackedParentRefs.isEmpty() && rowValues instanceof IndexedRow ir) {
            for (int i = 0; i < trackedNumericIndices.length; i++) {
                monitor.recordColumnValue(tableName, trackedNumericColsLower[i], ir.getByIndex(trackedNumericIndices[i]));
            }
            if (reusableCatSeasMap != null) {
                for (int i = 0; i < trackedCatSeasIndices.length; i++) {
                    reusableCatSeasMap.put(trackedCatSeasNames[i], ir.getByIndex(trackedCatSeasIndices[i]));
                }
                monitor.recordCategoricalAndSeasonal(tableName, reusableCatSeasMap);
            }
            return;
        }
        if (!trackedLocalColsLower.isEmpty() || !trackedParentRefs.isEmpty()) {
            Map<String, Double> vals = new HashMap<>((trackedLocalColsLower.size() + trackedParentRefs.size()) * 2 + 2);
            for (Map.Entry<String, Object> e : rowValues.entrySet()) {
                String lower = e.getKey().toLowerCase(Locale.ROOT);
                if (trackedLocalColsLower.contains(lower)) {
                    double n = StatisticalFidelityMonitor.toNumeric(e.getValue());
                    if (Double.isFinite(n)) vals.put(lower, n);
                }
            }
            if (parentCtx != null && !parentCtx.isEmpty()) {
                for (String pRef : trackedParentRefs) {
                    Object raw = parentCtx.resolvePath(pRef);
                    double n = StatisticalFidelityMonitor.toNumeric(raw);
                    if (Double.isFinite(n)) vals.put(pRef.trim().toLowerCase(Locale.ROOT), n);
                }
            }
            monitor.recordTableRow(tableName, vals);
        }
        monitor.recordCategoricalAndSeasonal(tableName, rowValues);
    }

    private static LocalDate toLocalDate(Object val) {
        if (val instanceof LocalDate ld) return ld;
        if (val instanceof LocalDateTime ldt) return ldt.toLocalDate();
        return null;
    }

    private static Object toTypedValue(CompiledChild ch, double sampled, RandomGenerator rng) {
        ColumnDef col = ch.column();
        if (ch.isTemporal()) {
            long epochDay = Math.clamp(Math.round(sampled), Math.round(ch.min()), Math.round(ch.max()));
            LocalDate date = LocalDate.ofEpochDay(epochDay);
            if (ch.isTimestamp()) {
                LocalTime time = ch.seasonal() != null
                        ? ch.seasonal().sampleTime(rng)
                        : LocalTime.of(rng.nextInt(24), rng.nextInt(60), rng.nextInt(60));
                return LocalDateTime.of(date, time);
            }
            return date;
        }
        return switch (col.logicalType()) {
            case INTEGER -> (int) Math.round(sampled);
            case BIGINT -> Math.round(sampled);
            case DOUBLE -> sampled;
            case DECIMAL -> {
                int scale = DistributionSampler.resolveScale(col, ch.rule());
                BigDecimal bd = BigDecimal.valueOf(sampled);
                BigDecimal lo = BigDecimal.valueOf(ch.min());
                BigDecimal hi = BigDecimal.valueOf(ch.max());
                if (bd.compareTo(lo) < 0) bd = lo;
                if (bd.compareTo(hi) > 0) bd = hi;
                yield bd.setScale(scale, RoundingMode.HALF_UP);
            }
            default -> DistributionSampler.fitLength(Long.toString(Math.round(sampled)), col);
        };
    }

    private static Long computeParentEntitySeed(
            CompiledCopula cc,
            ParentContext parentCtx,
            RowAssignmentPlanner.RowAssignment assignment,
            int[] pickedParentOrdinals,
            long tableSeed
    ) {
        if (cc.drivingFk() == null) return null;
        int parentOrd = -1;
        if (assignment != null && assignment.drivingFk() != null
                && assignment.drivingFk().equals(cc.drivingFk()) && assignment.drivingParentOrdinal() >= 0) {
            parentOrd = assignment.drivingParentOrdinal();
        } else if (pickedParentOrdinals != null && cc.drivingFkIndex() >= 0
                && cc.drivingFkIndex() < pickedParentOrdinals.length) {
            parentOrd = pickedParentOrdinals[cc.drivingFkIndex()];
        }
        if (cc.drivingParentPool() != null && parentOrd >= 0 && parentOrd < cc.drivingParentPool().size()) {
            long parentUid = cc.drivingParentPool().getLineageUid(parentOrd);
            return CounterRng.mix64(tableSeed ^ ((cc.groupIndex() + 1L) * 0x9E3779B97F4A7C15L) ^ parentUid);
        }
        if (parentCtx == null || parentCtx.isEmpty()) return null;
        Map<String, Object> parentRow = parentCtx.fkParentRow(cc.drivingFk().sourceColumns().getFirst());
        if (parentRow == null) parentRow = parentCtx.fkParentRow(cc.drivingFk().targetTable().qualifiedName());
        if (parentRow == null) parentRow = parentCtx.drivingParent();
        if (parentRow == null || parentRow.isEmpty()) return null;
        long h = tableSeed ^ ((cc.groupIndex() + 1L) * 0x9E3779B97F4A7C15L);
        for (String pkCol : cc.drivingFk().targetColumns()) {
            Object v = CaseInsensitiveRowView.getCI(parentRow, pkCol);
            h = (h ^ (v == null ? 0L : v.toString().hashCode())) * 0xBF58476D1CE4E5B9L;
        }
        return h ^ (h >>> 31);
    }

    private static boolean hasOverride(
            RowAssignmentPlanner.RowAssignment assignment,
            TableConfig.ScenarioConfig activeScenario,
            String colName
    ) {
        if (assignment != null && !assignment.ruleOverrides().isEmpty()) {
            for (String k : assignment.ruleOverrides().keySet()) {
                if (k.equalsIgnoreCase(colName)) return true;
            }
        }
        if (activeScenario != null && activeScenario.getColumnOverrides() != null) {
            for (String k : activeScenario.getColumnOverrides().keySet()) {
                if (k.equalsIgnoreCase(colName)) return true;
            }
        }
        return false;
    }
}
