package dev.sdg.core.view;

import dev.sdg.core.config.*;
import dev.sdg.core.schema.*;
import dev.sdg.core.stats.DistributionFactory;
import dev.sdg.core.view.ViewSynthesisModels.ApplyMode;
import dev.sdg.core.view.ViewSynthesisModels.ViewPredicate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

/**
 * Per-column constraint merger and rule synthesizer used by {@link ViewConstraintCompiler}.
 * Combines multiple predicates per {@code (table, column)} into conflict-free SDG column rules
 * and same-table cross-column invariants.
 */
final class ViewColumnRuleBuilder {

    private static final List<String> SAFE_STRING_CANDIDATES = List.of("ACTIVE", "OPEN", "VALID", "OK", "STD", "GEN");

    static final class ColSpec {
        String equalsLiteral;
        String contradiction;
        List<String> inValues;
        final Set<String> excludedValues = new LinkedHashSet<>();
        BigDecimal numMin;
        boolean numMinStrict;
        BigDecimal numMax;
        boolean numMaxStrict;
        String dateMin;
        boolean dateMinStrict;
        String dateMax;
        boolean dateMaxStrict;
        String likePattern;
        boolean requireNull;
        boolean requireNotNull;
        boolean hasNonNullPredicate;

        void tightenNumericMin(BigDecimal candidate, boolean strict) {
            if (numMin == null || candidate.compareTo(numMin) > 0) {
                numMin = candidate;
                numMinStrict = strict;
            } else if (candidate.compareTo(numMin) == 0) {
                numMinStrict = numMinStrict || strict;
            }
        }

        void tightenNumericMax(BigDecimal candidate, boolean strict) {
            if (numMax == null || candidate.compareTo(numMax) < 0) {
                numMax = candidate;
                numMaxStrict = strict;
            } else if (candidate.compareTo(numMax) == 0) {
                numMaxStrict = numMaxStrict || strict;
            }
        }
    }

    private ViewColumnRuleBuilder() {}

    static void absorbPredicate(ColSpec spec, ViewPredicate p, ColumnDef col) {
        String op = p.operator();
        if ("IS NULL".equals(op)) { spec.requireNull = true; return; }
        if ("IS NOT NULL".equals(op)) { spec.requireNotNull = true; return; }
        spec.hasNonNullPredicate = true;
        if ("=".equals(op) && !p.literalValues().isEmpty()) {
            String lit = p.literalValues().getFirst();
            if (spec.equalsLiteral != null && !spec.equalsLiteral.equalsIgnoreCase(lit)) {
                spec.contradiction = "Conflicting equality predicates '" + spec.equalsLiteral + "' vs '" + lit + "'";
            }
            spec.equalsLiteral = lit;
        } else if ("!=".equals(op) && !p.literalValues().isEmpty()) {
            spec.excludedValues.add(p.literalValues().getFirst());
        } else if ("IN".equals(op) && !p.literalValues().isEmpty()) {
            if (spec.inValues == null) spec.inValues = new ArrayList<>(p.literalValues());
            else {
                Set<String> allowedUpper = new LinkedHashSet<>();
                for (String v : p.literalValues()) allowedUpper.add(v.toUpperCase(Locale.ROOT));
                spec.inValues.removeIf(v -> !allowedUpper.contains(v.toUpperCase(Locale.ROOT)));
            }
        } else if ("NOT IN".equals(op)) {
            spec.excludedValues.addAll(p.literalValues());
        } else if ("LIKE".equals(op) && !p.literalValues().isEmpty()) {
            spec.likePattern = p.literalValues().getFirst();
        } else if ("BETWEEN".equals(op) && p.literalValues().size() == 2) {
            absorbBound(spec, ">=", p.literalValues().get(0), col);
            absorbBound(spec, "<=", p.literalValues().get(1), col);
        } else if (!p.literalValues().isEmpty() && (">".equals(op) || ">=".equals(op) || "<".equals(op) || "<=".equals(op))) {
            absorbBound(spec, op, p.literalValues().getFirst(), col);
        }
    }

    private static void absorbBound(ColSpec spec, String op, String literal, ColumnDef col) {
        boolean strict = ">".equals(op) || "<".equals(op);
        boolean isLower = ">".equals(op) || ">=".equals(op);
        if (DistributionFactory.isTemporalType(col.logicalType())) {
            if (isLower) { spec.dateMin = literal; spec.dateMinStrict = strict; }
            else { spec.dateMax = literal; spec.dateMaxStrict = strict; }
            return;
        }
        BigDecimal bd = ViewSqlLiterals.tryBigDecimal(literal);
        if (bd != null) {
            if (isLower) spec.tightenNumericMin(bd, strict);
            else spec.tightenNumericMax(bd, strict);
        }
    }

    static ColumnRuleConfig buildColumnRule(
            TableDef td, ColumnDef col, ColSpec spec, ColumnRuleConfig baseRule,
            LocalDate refDate, List<String> issues
    ) {
        String colLabel = td.id().qualifiedName() + "." + col.name();
        if (spec.contradiction != null) { issues.add(spec.contradiction + " on " + colLabel); return null; }
        if (spec.requireNull) {
            if (!col.nullable()) {
                issues.add("View requires " + colLabel + " IS NULL, but column is NOT NULL in schema.");
                return null;
            }
            ColumnRuleConfig r = new ColumnRuleConfig();
            r.setType(GeneratorType.AUTO);
            r.setNullRate(1.0);
            return r;
        }

        ColumnRuleConfig rule = new ColumnRuleConfig();
        if (col.nullable() && (spec.requireNotNull || spec.hasNonNullPredicate)) rule.setNullRate(0.0);

        if (spec.equalsLiteral != null) {
            if (containsIgnoreCase(spec.excludedValues, spec.equalsLiteral)) {
                issues.add("Contradictory predicates require and exclude '" + spec.equalsLiteral + "' on " + colLabel);
                return null;
            }
            rule.setType(GeneratorType.CONSTANT);
            rule.setConstantValue(coerceConstant(spec.equalsLiteral, col));
            return rule;
        }
        if (spec.inValues != null) {
            List<String> allowed = filterExcluded(spec.inValues, spec.excludedValues);
            if (allowed.isEmpty()) { issues.add("Contradictory predicates leave no allowed values for " + colLabel); return null; }
            setCodeSetOrConstant(rule, allowed, col);
            return rule;
        }
        if (spec.likePattern != null) { applyLikePattern(rule, spec.likePattern, col); return rule; }
        if ((spec.dateMin != null || spec.dateMax != null) && DistributionFactory.isTemporalType(col.logicalType())) {
            applyTemporalBounds(rule, spec, refDate, colLabel, issues);
            return rule;
        }
        if ((spec.numMin != null || spec.numMax != null) && DistributionFactory.isNumericType(col.logicalType())) {
            applyNumericBounds(rule, td, col, spec, colLabel, issues);
            return rule;
        }
        if (!spec.excludedValues.isEmpty()) { applyExclusions(rule, td, col, spec.excludedValues, baseRule, refDate); return rule; }
        if (spec.requireNotNull && col.nullable()) {
            rule.setType(baseRule != null && baseRule.getType() != null ? baseRule.getType() : GeneratorType.AUTO);
            rule.setNullRate(0.0);
            return rule;
        }
        return null;
    }

    static void compileCrossColumnPredicates(
            TableDef td,
            List<ViewPredicate> preds,
            Map<String, ColumnRuleConfig> tableRules,
            List<RowInvariantConfig> invariants,
            ApplyMode mode,
            List<String> summaries
    ) {
        for (ViewPredicate p : preds) {
            ColumnDef lhs = td.findColumn(p.targetColumn()).orElse(null);
            ColumnDef rhs = td.findColumn(p.rhsColumn()).orElse(null);
            if (lhs == null || rhs == null) continue;
            String op = p.operator();

            if (DistributionFactory.isTemporalType(lhs.logicalType())
                    && DistributionFactory.isTemporalType(rhs.logicalType())
                    && (">".equals(op) || ">=".equals(op) || "<".equals(op) || "<=".equals(op))) {
                boolean strict = ">".equals(op) || "<".equals(op);
                boolean lhsAfterRhs = ">".equals(op) || ">=".equals(op);
                int lhsIdx = columnIndex(td, lhs.name());
                int rhsIdx = columnIndex(td, rhs.name());
                boolean ts = lhs.logicalType() == LogicalType.TIMESTAMP || rhs.logicalType() == LogicalType.TIMESTAMP;
                int minGap = (strict || ts) ? 1 : 0;

                if (mode == ApplyMode.SAVE_SCENARIO && lhsIdx < rhsIdx) {
                    addRelativeDateRule(td, rhs, lhs.name(), lhsAfterRhs ? -30 : minGap,
                            lhsAfterRhs ? -Math.max(1, minGap) : 30, tableRules, summaries);
                } else {
                    addRelativeDateRule(td, lhsAfterRhs ? lhs : rhs, (lhsAfterRhs ? rhs : lhs).name(),
                            minGap, 30, tableRules, summaries);
                }
            } else if ("=".equals(op) && !tableRules.containsKey(lhs.name())) {
                ColumnRuleConfig comp = new ColumnRuleConfig();
                comp.setType(GeneratorType.COMPUTED);
                comp.setExpression("#row['" + rhs.name() + "']");
                if (lhs.nullable()) comp.setNullRate(0.0);
                tableRules.put(lhs.name(), comp);
                summaries.add(td.id().qualifiedName() + "." + lhs.name() + " -> COMPUTED = " + rhs.name());
            }

            if (mode == ApplyMode.MERGE_PROJECT_RULES) {
                String spelOp = "=".equals(op) ? "==" : op;
                String expr = "#row['" + lhs.name() + "'] != null && #row['" + rhs.name() + "'] != null"
                        + " && #row['" + lhs.name() + "'] " + spelOp + " #row['" + rhs.name() + "']";
                RowInvariantConfig ri = RowInvariantConfig.of("view_" + lhs.name() + "_" + rhs.name(), expr);
                ri.setMaxRetries(50);
                invariants.add(ri);
                summaries.add(td.id().qualifiedName() + " rowInvariant: " + lhs.name() + " " + op + " " + rhs.name());
            }
        }
    }

    private static void applyNumericBounds(
            ColumnRuleConfig rule, TableDef td, ColumnDef col, ColSpec spec, String colLabel, List<String> issues
    ) {
        boolean integral = col.logicalType() == LogicalType.INTEGER || col.logicalType() == LogicalType.BIGINT;
        int scale = col.scale() != null ? col.scale() : 2;
        BigDecimal step = integral ? BigDecimal.ONE : BigDecimal.ONE.movePointLeft(Math.max(1, scale));

        BigDecimal min = spec.numMin;
        BigDecimal max = spec.numMax;
        if (min != null && spec.numMinStrict) min = min.add(step);
        if (max != null && spec.numMaxStrict) max = max.subtract(step);

        for (String ex : spec.excludedValues) {
            BigDecimal exBd = ViewSqlLiterals.tryBigDecimal(ex);
            if (exBd != null && min != null && exBd.compareTo(min) == 0) min = min.add(step);
            if (exBd != null && max != null && exBd.compareTo(max) == 0) max = max.subtract(step);
        }
        for (CheckConstraintDef ck : td.checkConstraintsForColumn(col.name())) {
            if (ck.minValue() != null && (min == null || ck.minValue().compareTo(min) > 0)) min = ck.minValue();
            if (ck.maxValue() != null && (max == null || ck.maxValue().compareTo(max) < 0)) max = ck.maxValue();
        }
        BigDecimal colMax = maxValueForColumn(col);
        if (min != null && max == null) {
            max = min.max(BigDecimal.ZERO).multiply(BigDecimal.valueOf(2)).add(BigDecimal.valueOf(1000));
            if (colMax != null && max.compareTo(colMax) > 0 && colMax.compareTo(min) >= 0) {
                max = colMax;
            }
        } else if (max != null && min == null) {
            min = max.signum() >= 0 ? BigDecimal.ZERO : max.subtract(BigDecimal.valueOf(1000));
        }
        if (min != null && max != null && min.compareTo(max) > 0) {
            issues.add("Contradictory numeric bounds [" + min + ", " + max + "] on " + colLabel);
        }
        rule.setType(GeneratorType.RANGE);
        rule.setMin(min);
        rule.setMax(max);
    }

    private static void applyTemporalBounds(
            ColumnRuleConfig rule, ColSpec spec, LocalDate refDate, String colLabel, List<String> issues
    ) {
        String startExpr = adjustDateBound(spec.dateMin, spec.dateMinStrict, true, refDate);
        String endExpr = adjustDateBound(spec.dateMax, spec.dateMaxStrict, false, refDate);
        LocalDate start = ViewSqlLiterals.parseDateSafe(startExpr, refDate);
        LocalDate end = ViewSqlLiterals.parseDateSafe(endExpr, refDate);

        if (start != null && end == null) {
            LocalDate defaultEnd = start.isAfter(refDate) ? start.plusDays(180) : refDate;
            endExpr = start.isAfter(refDate) ? defaultEnd.toString() : "TODAY";
            end = defaultEnd;
        } else if (end != null && start == null) {
            LocalDate defaultStart = end.minusDays(180);
            startExpr = defaultStart.toString();
            start = defaultStart;
        }
        if (start != null && end != null && start.isAfter(end)) {
            issues.add("Contradictory temporal bounds [" + startExpr + ", " + endExpr + "] on " + colLabel);
        }
        rule.setType(GeneratorType.RANGE);
        rule.setStartDate(startExpr);
        rule.setEndDate(endExpr);
    }

    private static void applyLikePattern(ColumnRuleConfig rule, String pattern, ColumnDef col) {
        int maxLen = col.effectiveMaxLength(24);
        if (!pattern.contains("%") && !pattern.contains("_")) {
            rule.setType(GeneratorType.CONSTANT);
            rule.setConstantValue(pattern);
        } else if (!containsPatternWildcard(pattern)) {
            rule.setType(GeneratorType.PATTERN);
            rule.setMask(expandLikeToRule(pattern, maxLen, false));
        } else {
            rule.setType(GeneratorType.REGEX);
            rule.setRegex(expandLikeToRule(pattern, maxLen, true));
        }
    }

    private static void applyExclusions(
            ColumnRuleConfig rule, TableDef td, ColumnDef col, Set<String> excluded,
            ColumnRuleConfig baseRule, LocalDate refDate
    ) {
        for (CheckConstraintDef ck : td.checkConstraintsForColumn(col.name())) {
            if (ck.hasAllowedValues()) {
                List<String> remaining = filterExcluded(ck.allowedValues(), excluded);
                if (!remaining.isEmpty()) {
                    setCodeSetOrConstant(rule, remaining, col);
                    return;
                }
            }
        }
        if (baseRule != null && baseRule.getType() == GeneratorType.CODE_SET
                && baseRule.getValues() != null && !baseRule.getValues().isEmpty()) {
            List<String> baseVals = baseRule.getValues().stream().map(ColumnRuleConfig.WeightedValue::getValue).toList();
            List<String> remaining = filterExcluded(baseVals, excluded);
            if (!remaining.isEmpty()) {
                setCodeSetOrConstant(rule, remaining, col);
                return;
            }
        }
        if (col.logicalType() == LogicalType.BOOLEAN) {
            boolean exclTrue = excluded.stream().anyMatch(v -> "true".equalsIgnoreCase(v) || "1".equals(v));
            rule.setType(GeneratorType.CONSTANT);
            rule.setConstantValue(!exclTrue);
            return;
        }
        if (DistributionFactory.isNumericType(col.logicalType())) {
            BigDecimal maxExcl = BigDecimal.ZERO;
            for (String ex : excluded) {
                BigDecimal bd = ViewSqlLiterals.tryBigDecimal(ex);
                if (bd != null && bd.compareTo(maxExcl) > 0) maxExcl = bd;
            }
            BigDecimal safeMin = maxExcl.add(BigDecimal.ONE);
            BigDecimal safeMax = safeMin.add(BigDecimal.valueOf(500));
            BigDecimal colMax = maxValueForColumn(col);
            if (colMax != null && safeMax.compareTo(colMax) > 0 && colMax.compareTo(safeMin) >= 0) {
                safeMax = colMax;
            }
            rule.setType(GeneratorType.RANGE);
            rule.setMin(safeMin);
            rule.setMax(safeMax);
            return;
        }
        if (DistributionFactory.isTemporalType(col.logicalType())) {
            LocalDate maxDate = refDate.minusDays(90);
            for (String ex : excluded) {
                LocalDate parsed = ViewSqlLiterals.parseDateSafe(ex, refDate);
                if (parsed != null && parsed.isAfter(maxDate)) maxDate = parsed;
            }
            rule.setType(GeneratorType.RANGE);
            rule.setStartDate(maxDate.plusDays(1).toString());
            rule.setEndDate(maxDate.plusDays(180).toString());
            return;
        }
        int maxLen = col.effectiveMaxLength(16);
        List<String> safe = new ArrayList<>();
        for (String cand : SAFE_STRING_CANDIDATES) {
            String fitted = cand.length() > maxLen ? cand.substring(0, maxLen) : cand;
            if (!containsIgnoreCase(excluded, fitted) && !safe.contains(fitted)) {
                safe.add(fitted);
                if (safe.size() == 3) break;
            }
        }
        if (safe.isEmpty()) safe.add("V1".substring(0, Math.min(2, maxLen)));
        setCodeSetOrConstant(rule, safe, col);
    }

    static String summarizeRule(ColumnRuleConfig rule) {
        if (rule.getType() == GeneratorType.CONSTANT) return "CONSTANT(" + rule.getConstantValue() + ")";
        if (rule.getType() == GeneratorType.CODE_SET) {
            return "CODE_SET(" + (rule.getValues() != null ? rule.getValues().size() : 0) + " values)";
        }
        if (rule.getType() == GeneratorType.RANGE) {
            return rule.getStartDate() != null || rule.getEndDate() != null
                    ? "RANGE[" + rule.getStartDate() + ".." + rule.getEndDate() + "]"
                    : "RANGE[" + rule.getMin() + ".." + rule.getMax() + "]";
        }
        if (rule.getType() == GeneratorType.PATTERN) return "PATTERN(" + rule.getMask() + ")";
        if (rule.getType() == GeneratorType.REGEX) return "REGEX(" + rule.getRegex() + ")";
        return rule.getType() + (rule.getNullRate() != null ? " (nullRate=" + rule.getNullRate() + ")" : "");
    }

    private static void setCodeSetOrConstant(ColumnRuleConfig rule, List<String> vals, ColumnDef col) {
        if (vals.size() == 1) {
            rule.setType(GeneratorType.CONSTANT);
            rule.setConstantValue(coerceConstant(vals.getFirst(), col));
        } else {
            rule.setType(GeneratorType.CODE_SET);
            List<ColumnRuleConfig.WeightedValue> wv = new ArrayList<>(vals.size());
            for (String v : vals) wv.add(new ColumnRuleConfig.WeightedValue(v, 1));
            rule.setValues(wv);
        }
    }

    private static List<String> filterExcluded(List<String> vals, Set<String> excluded) {
        if (excluded.isEmpty()) return new ArrayList<>(vals);
        List<String> out = new ArrayList<>();
        for (String v : vals) {
            if (!containsIgnoreCase(excluded, v)) out.add(v);
        }
        return out;
    }

    private static boolean containsIgnoreCase(Set<String> set, String target) {
        for (String s : set) {
            if (s.equalsIgnoreCase(target)) return true;
        }
        return false;
    }

    private static Object coerceConstant(String literal, ColumnDef col) {
        String trimmed = literal.trim();
        try {
            return switch (col.logicalType()) {
                case INTEGER -> new BigDecimal(trimmed).intValue();
                case BIGINT -> new BigDecimal(trimmed).longValue();
                case DECIMAL -> new BigDecimal(trimmed);
                case DOUBLE -> Double.parseDouble(trimmed);
                case BOOLEAN -> Boolean.parseBoolean(trimmed);
                default -> literal;
            };
        } catch (NumberFormatException ignored) {
            return literal;
        }
    }

    private static boolean containsPatternWildcard(String pattern) {
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == 'a' || c == '#' || c == '?' || c == '*') return true;
        }
        return false;
    }

    private static String expandLikeToRule(String pattern, int maxLen, boolean regexMode) {
        String literalOnly = pattern.replace("%", "").replace("_", "");
        int remaining = Math.max(0, maxLen - literalOnly.length());
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '%') {
                int take = Math.min(4, remaining);
                remaining -= take;
                if (take > 0) sb.append(regexMode ? "[A-Z0-9]{" + take + "}" : "*".repeat(take));
            } else if (c == '_') {
                if (remaining > 0) {
                    remaining--;
                    sb.append(regexMode ? "[A-Z0-9]" : "*");
                }
            } else {
                sb.append(regexMode && ".^$*+?()[]{}|\\".indexOf(c) >= 0 ? "\\" + c : String.valueOf(c));
            }
        }
        return sb.toString();
    }

    private static String adjustDateBound(String raw, boolean strict, boolean isLower, LocalDate refDate) {
        if (raw == null || !strict) return raw;
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        if (upper.startsWith("TODAY") || upper.startsWith("NOW")) {
            return raw.trim() + (isLower ? "+1d" : "-1d");
        }
        LocalDate d = ViewSqlLiterals.parseDateSafe(raw, refDate);
        return d != null ? (isLower ? d.plusDays(1) : d.minusDays(1)).toString() : raw;
    }

    private static void addRelativeDateRule(
            TableDef td, ColumnDef target, String anchorCol, int minDays, int maxDays,
            Map<String, ColumnRuleConfig> tableRules, List<String> summaries
    ) {
        if (tableRules.containsKey(target.name())) return;
        ColumnRuleConfig rel = new ColumnRuleConfig();
        rel.setType(GeneratorType.RELATIVE_DATE);
        rel.setAfterColumn(anchorCol);
        rel.setMinDays(minDays);
        rel.setMaxDays(maxDays);
        if (target.nullable()) rel.setNullRate(0.0);
        tableRules.put(target.name(), rel);
        summaries.add(td.id().qualifiedName() + "." + target.name()
                + " -> RELATIVE_DATE(" + anchorCol + " [" + minDays + ".." + maxDays + "d])");
    }

    private static BigDecimal maxValueForColumn(ColumnDef col) {
        if (col.logicalType() != LogicalType.DECIMAL || col.precision() == null || col.precision() <= 0) {
            return null;
        }
        int scale = col.scale() != null && col.scale() >= 0 ? col.scale() : 0;
        int intDigits = col.precision() - scale;
        if (intDigits <= 0 || intDigits > 18) return null;
        BigDecimal unit = BigDecimal.ONE.movePointLeft(scale);
        return BigDecimal.TEN.pow(intDigits).subtract(unit);
    }

    private static int columnIndex(TableDef td, String colName) {
        List<ColumnDef> cols = td.generatableColumns();
        for (int i = 0; i < cols.size(); i++) {
            if (cols.get(i).name().equalsIgnoreCase(colName)) return i;
        }
        return -1;
    }
}
