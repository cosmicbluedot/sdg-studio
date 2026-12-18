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
            int groupIndex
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

    private TableCopulaRuntime(
            String tableName,
            List<CompiledCopula> copulas,
            Set<String> trackedLocalColsLower,
            Set<String> trackedParentRefs,
            List<CompiledRelDateLag> relDateLags,
            Map<String, ConditionalGaussianCopula.MarginalAdapter> explicitMarginalsLower
    ) {
        this.tableName = tableName;
        this.copulas = copulas;
        this.trackedLocalColsLower = trackedLocalColsLower;
        this.trackedParentRefs = trackedParentRefs;
        this.relDateLags = relDateLags;
        this.explicitMarginalsLower = explicitMarginalsLower;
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
        TableDef table = tp.table();
        String tableName = table.id().qualifiedName();
        LocalDate refDate = refTime.toLocalDate();
        Set<String> hardOwnedUpper = collectHardOwnedUpper(tc);
        Set<String> overrideOwnedUpper = collectOverrideOwnedUpper(tc);

        Map<String, ConditionalGaussianCopula.MarginalAdapter> ownMarginals = new HashMap<>();
        Set<String> trackedLocalLower = new HashSet<>();
        Set<String> trackedParentRefs = new LinkedHashSet<>();
        List<CompiledRelDateLag> relDateLags = new ArrayList<>();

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
                TemporalInfo ti = resolveTemporal(rule, refDate);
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
                        } else if ("RECENT_WEIGHTED".equals(d)) {
                            double[] probs = new double[12];
                            for (int i = 0; i < 12; i++) {
                                double loF = i == 0 ? 0.0 : Math.exp(-3.5 * (1.0 - i / 12.0));
                                double hiF = Math.exp(-3.5 * (1.0 - (i + 1.0) / 12.0));
                                probs[i] = Math.max(0.0, hiF - loF);
                            }
                            monitor.registerSeasonal(tableName, col.name(), "RECENT_WEIGHTED",
                                    Math.round(ti.startEpoch()), Math.round(ti.endEpoch()), probs);
                        }
                    }
                }
            }
        }

        // 2. Compile LinkedColumnsConfig groups into ConditionalGaussianCopula instances
        List<CompiledCopula> compiled = new ArrayList<>();
        ForeignKeyDef drivingFk = ParentProjectionAnalyzer.resolveDrivingFk(tp, tc);
        List<LinkedColumnsConfig> groups = tc != null ? tc.getLinkedColumns() : List.of();

        for (int gi = 0; gi < groups.size(); gi++) {
            LinkedColumnsConfig g = groups.get(gi);
            String ruleLabel = (g.getName() != null && !g.getName().isBlank()) ? g.getName() : "Linked #" + (gi + 1);

            List<String> childNames = new ArrayList<>();
            List<ConditionalGaussianCopula.MarginalAdapter> childAdapters = new ArrayList<>();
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
                    TemporalInfo ti = resolveTemporal(rule, refDate);
                    if (ti == null) continue;
                    childNames.add(col.name());
                    childAdapters.add(ti.adapter());
                    compiledChildren.add(new CompiledChild(
                            col, rule, ti.startEpoch(), ti.endEpoch(),
                            true, col.logicalType() == LogicalType.TIMESTAMP, ti.seasonal(), hardOwned));
                } else {
                    double[] bounds = DistributionFactory.resolveEffectiveNumericBounds(table, col, rule);
                    UnivariateDistribution dist = DistributionFactory.fromRule(rule, bounds[0], bounds[1]);
                    childNames.add(col.name());
                    childAdapters.add(ConditionalGaussianCopula.ofDistribution(dist));
                    compiledChildren.add(new CompiledChild(
                            col, rule, bounds[0], bounds[1], false, false, null, hardOwned));
                }
                trackedLocalLower.add(col.name().toLowerCase(Locale.ROOT));
            }
            if (childNames.isEmpty()) continue;

            List<String> parentRefs = g.effectiveParentColumns();
            List<ConditionalGaussianCopula.MarginalAdapter> parentAdapters = new ArrayList<>(parentRefs.size());
            for (String pRef : parentRefs) {
                ConditionalGaussianCopula.MarginalAdapter adapter =
                        resolveParentMarginal(tp, drivingFk, pRef, parentPools, marginalsByTable);
                parentAdapters.add(adapter);
                trackedParentRefs.add(pRef);
            }

            List<String> orderedVars = new ArrayList<>(childNames.size() + parentRefs.size());
            orderedVars.addAll(childNames);
            orderedVars.addAll(parentRefs);
            double[][] rawMatrix = ConditionalGaussianCopula.buildRawMatrix(orderedVars, g.getCorrelations());
            double rho = g.getWithinParentConsistency() != null ? g.getWithinParentConsistency() : 0.0;

            ConditionalGaussianCopula copula = new ConditionalGaussianCopula(
                    childNames, childAdapters, parentRefs, parentAdapters, rawMatrix, rho, g.getTailDegreesOfFreedom());
            compiled.add(new CompiledCopula(copula, compiledChildren, parentRefs, drivingFk, gi));

            for (LinkedColumnsConfig.CorrelationPair pair : g.getCorrelations()) {
                if (pair == null || pair.getColumnA() == null || pair.getColumnB() == null) continue;
                monitor.registerCorrelationPair(tableName, ruleLabel, pair.getColumnA(), pair.getColumnB(),
                        pair.getR(), g.getTailDegreesOfFreedom());
            }
        }

        return new TableCopulaRuntime(tableName, compiled, trackedLocalLower, trackedParentRefs,
                List.copyOf(relDateLags), ownMarginals);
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
        if (copulas.isEmpty()) return;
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
            Long parentEntitySeed = computeParentEntitySeed(cc, parentCtx, tableSeed);
            double[] sampled = cc.copula().sampleRow(observed, parentEntitySeed, rng);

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
        if (!monitor.tracksTable(tableName)) return;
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

    private static Long computeParentEntitySeed(CompiledCopula cc, ParentContext parentCtx, long tableSeed) {
        if (cc.drivingFk() == null || parentCtx == null || parentCtx.isEmpty()) return null;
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

    private record TemporalInfo(
            ConditionalGaussianCopula.MarginalAdapter adapter,
            double startEpoch,
            double endEpoch,
            SeasonalTemporalDistribution seasonal
    ) {}

    private static TemporalInfo resolveTemporal(ColumnRuleConfig rule, LocalDate refDate) {
        LocalDate start = DistributionSampler.DEFAULT_START_DATE;
        LocalDate end = DistributionSampler.DEFAULT_END_DATE;
        if (rule != null) {
            if (rule.getStartDate() != null && !rule.getStartDate().isBlank() && !rule.getStartDate().contains("#")
                    && DynamicDateParser.isValid(rule.getStartDate())) {
                start = DynamicDateParser.parseDate(rule.getStartDate(), refDate);
            }
            if (rule.getEndDate() != null && !rule.getEndDate().isBlank() && !rule.getEndDate().contains("#")
                    && DynamicDateParser.isValid(rule.getEndDate())) {
                end = DynamicDateParser.parseDate(rule.getEndDate(), refDate);
            }
        }
        if (start.isAfter(end)) { LocalDate tmp = start; start = end; end = tmp; }
        long sEp = start.toEpochDay();
        long eEp = end.toEpochDay();
        String dist = rule != null ? DistributionFactory.normalizeName(rule.getDistribution()) : "UNIFORM";
        if ("SEASONAL".equals(dist)) {
            SeasonalTemporalDistribution seasonal = DistributionSampler.getOrBuildSeasonal(
                    start, end, rule != null ? rule.getSeasonalPattern() : null,
                    rule != null && Boolean.TRUE.equals(rule.getBusinessDaysOnly()), refDate);
            return new TemporalInfo(new ConditionalGaussianCopula.MarginalAdapter() {
                @Override public double cdf(double value) { return seasonal.cdf(LocalDate.ofEpochDay(Math.round(value))); }
                @Override public double sampleFromUniform(double u) { return seasonal.inverseCdfDate(u).toEpochDay(); }
            }, sEp, eEp, seasonal);
        }
        if ("RECENT_WEIGHTED".equals(dist) && eEp > sEp) {
            long span = eEp - sEp;
            return new TemporalInfo(new ConditionalGaussianCopula.MarginalAdapter() {
                @Override
                public double cdf(double value) {
                    double frac = Math.clamp((value - sEp) / (double) span, 0.0, 1.0);
                    return Math.exp(-3.5 * (1.0 - frac));
                }
                @Override
                public double sampleFromUniform(double u) {
                    double cu = Math.clamp(u, 1e-9, 1.0);
                    double backFrac = Math.min(1.0, -Math.log(cu) / 3.5);
                    return sEp + (1.0 - backFrac) * span;
                }
            }, sEp, eEp, null);
        }
        UniformDistribution uniform = new UniformDistribution(sEp, eEp, 0.0);
        return new TemporalInfo(ConditionalGaussianCopula.ofDistribution(uniform), sEp, eEp, null);
    }

    private static ConditionalGaussianCopula.MarginalAdapter resolveParentMarginal(
            TablePlan tp,
            ForeignKeyDef drivingFk,
            String pRef,
            Map<TableId, List<Map<String, Object>>> parentPools,
            Map<TableId, Map<String, ConditionalGaussianCopula.MarginalAdapter>> marginalsByTable
    ) {
        String trimmed = pRef.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        TableId targetId = null;
        String colName = null;
        if (lower.startsWith("parent.") && drivingFk != null) {
            targetId = drivingFk.targetTable();
            colName = trimmed.substring("parent.".length());
        } else if (lower.startsWith("fk.")) {
            String rest = trimmed.substring("fk.".length());
            int dot = rest.indexOf('.');
            if (dot > 0 && dot < rest.length() - 1) {
                String fkKey = rest.substring(0, dot);
                colName = rest.substring(dot + 1);
                for (ForeignKeyDef fk : tp.activeForeignKeys()) {
                    boolean matchesSrc = fk.sourceColumns().stream().anyMatch(c -> c.equalsIgnoreCase(fkKey));
                    if (matchesSrc || fk.targetTable().name().equalsIgnoreCase(fkKey)
                            || fk.targetTable().sqlName().equalsIgnoreCase(fkKey)
                            || fk.targetTable().qualifiedName().equalsIgnoreCase(fkKey)) {
                        targetId = fk.targetTable();
                        break;
                    }
                }
            }
        }
        if (targetId == null || colName == null || colName.isBlank()) return null;

        Map<String, ConditionalGaussianCopula.MarginalAdapter> tableMap =
                marginalsByTable.computeIfAbsent(targetId, _ -> new HashMap<>());
        String colLower = colName.toLowerCase(Locale.ROOT);
        ConditionalGaussianCopula.MarginalAdapter existing = tableMap.get(colLower);
        if (existing != null) return existing;

        // Fallback: fit an exact empirical quantile CDF from the retained parent pool (covers EXISTING_DB, SEED_FILE, AUTO, COMPUTED)
        List<Map<String, Object>> pool = parentPools.getOrDefault(targetId, List.of());
        if (pool.isEmpty()) return null;
        double[] buf = new double[pool.size()];
        int count = 0;
        for (Map<String, Object> row : pool) {
            double v = StatisticalFidelityMonitor.toNumeric(CaseInsensitiveRowView.getCI(row, colName));
            if (Double.isFinite(v)) buf[count++] = v;
        }
        if (count < 2) return null;
        EmpiricalQuantileDistribution emp = EmpiricalQuantileDistribution.fromSamples(Arrays.copyOf(buf, count));
        ConditionalGaussianCopula.MarginalAdapter adapter = ConditionalGaussianCopula.ofDistribution(emp);
        tableMap.put(colLower, adapter);
        return adapter;
    }

    private static Set<String> collectHardOwnedUpper(TableConfig tc) {
        if (tc == null) return Set.of();
        Set<String> set = new HashSet<>();
        for (SiblingSplitConfig s : tc.getSiblingSplits()) {
            if (s.getColumn() != null) set.add(s.getColumn().toUpperCase(Locale.ROOT));
        }
        for (TableConfig.RollupRuleConfig r : tc.getRollups()) {
            if (r.getTargetColumn() != null) set.add(r.getTargetColumn().toUpperCase(Locale.ROOT));
        }
        if (tc.getLifecycleChain() != null) {
            if (tc.getLifecycleChain().getSequenceColumn() != null) set.add(tc.getLifecycleChain().getSequenceColumn().toUpperCase(Locale.ROOT));
            if (tc.getLifecycleChain().getDateColumn() != null) set.add(tc.getLifecycleChain().getDateColumn().toUpperCase(Locale.ROOT));
        }
        if (tc.getStateMachine() != null) {
            if (tc.getStateMachine().getStateColumn() != null) set.add(tc.getStateMachine().getStateColumn().toUpperCase(Locale.ROOT));
            if (tc.getStateMachine().getSequenceColumn() != null) set.add(tc.getStateMachine().getSequenceColumn().toUpperCase(Locale.ROOT));
            if (tc.getStateMachine().getDateColumn() != null) set.add(tc.getStateMachine().getDateColumn().toUpperCase(Locale.ROOT));
        }
        for (NonOverlappingRangeConfig nr : tc.getNonOverlappingRanges()) {
            if (nr.getStartColumn() != null) set.add(nr.getStartColumn().toUpperCase(Locale.ROOT));
            if (nr.getEndColumn() != null) set.add(nr.getEndColumn().toUpperCase(Locale.ROOT));
        }
        for (TimeSeriesDriftConfig ts : tc.getTimeSeriesDrifts()) {
            if (ts != null && ts.getColumn() != null) set.add(ts.getColumn().toUpperCase(Locale.ROOT));
        }
        for (CategoricalDependencyConfig cd : tc.getCategoricalDependencies()) {
            if (cd != null && cd.getTargetColumn() != null) set.add(cd.getTargetColumn().toUpperCase(Locale.ROOT));
        }
        return set;
    }

    private static Set<String> collectOverrideOwnedUpper(TableConfig tc) {
        if (tc == null) return Set.of();
        Set<String> set = new HashSet<>();
        if (tc.getLifecycleChain() != null) {
            for (var st : tc.getLifecycleChain().getSteps()) {
                for (String k : st.getColumnOverrides().keySet()) set.add(k.toUpperCase(Locale.ROOT));
            }
        }
        if (tc.getStateMachine() != null) {
            for (var st : tc.getStateMachine().getStates()) {
                for (String k : st.getColumnOverrides().keySet()) set.add(k.toUpperCase(Locale.ROOT));
            }
        }
        for (var pcr : tc.getParentCardinalityRules()) {
            for (String k : pcr.getColumnOverrides().keySet()) set.add(k.toUpperCase(Locale.ROOT));
        }
        return set;
    }
}
