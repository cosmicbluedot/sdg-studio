package dev.sdg.core.compiler;

import dev.sdg.core.config.BusinessInvariantConfig;
import dev.sdg.core.config.ChaosConfig;
import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.GeneratorType;
import dev.sdg.core.config.HolidayCalendarConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.SubsetConfig;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.LogicalType;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Package-private deterministic AST/template parser grounding natural-language rule prompts
 * in {@link SchemaModel} tables, columns, and foreign keys.
 */
final class RuleNlAstParser {

    private static final Pattern NUMBER_BETWEEN = Pattern.compile(
            "(?i)(?:between|from|in\\s+range)\\s+(-?\\d+(?:\\.\\d+)?)\\s+(?:and|to|\\.\\.)\\s+(-?\\d+(?:\\.\\d+)?)");
    private static final Pattern DATE_BETWEEN = Pattern.compile(
            "(?i)(?:between|from)\\s+(\\d{4}-\\d{2}-\\d{2}|TODAY(?:[+-]\\d+[dmy])?)\\s+(?:and|to)\\s+(\\d{4}-\\d{2}-\\d{2}|TODAY(?:[+-]\\d+[dmy])?)");
    private static final Pattern RELATIVE_DAYS = Pattern.compile(
            "(?i)(\\d+)\\s*(?:to|-)\\s*(\\d+)\\s+days?\\s+after\\s+([A-Za-z_][A-Za-z0-9_.]*)");
    private static final Pattern COMPARISON = Pattern.compile(
            "(?i)\\b([A-Za-z_][A-Za-z0-9_]*)\\s*(>=|<=|!=|==|=|>|<)\\s*('[^']*'|\"[^\"]*\"|-?\\d+(?:\\.\\d+)?|[A-Za-z_][A-Za-z0-9_]*)");
    private static final Pattern WEIGHTED_TOKEN = Pattern.compile(
            "['\"]?([A-Za-z0-9_ .-]{1,40})['\"]?\\s*\\(\\s*(\\d+)\\s*%?\\s*\\)");
    private static final Pattern NULL_RATE_PCT = Pattern.compile(
            "(?i)(\\d+(?:\\.\\d+)?)\\s*%\\s*(?:null|nulls|blank|missing)");
    private static final Pattern MIN_ROWS = Pattern.compile(
            "(?i)(?:at\\s+least|min(?:imum)?\\s+rows?)\\s+(\\d+)\\s*rows?");
    private static final Pattern MAX_ROWS = Pattern.compile(
            "(?i)(?:at\\s+most|max(?:imum)?\\s+rows?)\\s+(\\d+)\\s*rows?");
    private static final Pattern MIN_DISTINCT = Pattern.compile(
            "(?i)(?:at\\s+least|min(?:imum)?)\\s+(\\d+)\\s+distinct");
    private static final Pattern MAX_NULL_RATE = Pattern.compile(
            "(?i)(?:max(?:imum)?\\s+null\\s+rate|null\\s+rate\\s*(?:<=|<|at\\s+most|under))\\s*(\\d+(?:\\.\\d+)?)\\s*(%)?");
    private static final Pattern CARD_BOUNDS = Pattern.compile(
            "(?i)(\\d+)\\s*(?:to|-)\\s*(\\d+)\\s+(?:rows?|children|items|orders|lines|events)?\\s*(?:per|for\\s+each)");
    private static final Pattern CARD_AT_LEAST = Pattern.compile(
            "(?i)(?:at\\s+least|>=)\\s*(\\d+)\\s+([A-Za-z_][A-Za-z0-9_]*)");
    private static final Pattern PATTERN_MASK = Pattern.compile(
            "(?i)(?:pattern|mask|format)\\s+['\"`]([^'\"`\\s]{2,64})['\"`]");
    private static final Pattern REGEX_PAT = Pattern.compile(
            "(?i)(?:regex|matches)\\s+['\"`]([^'\"`]{2,120})['\"`]");
    private static final Pattern ISO_DATE = Pattern.compile("\\b(\\d{4}-\\d{2}-\\d{2})\\b");
    private static final Pattern PCT_NUM = Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*%");
    private static final Pattern INT_NUM = Pattern.compile("\\b(\\d+)\\b");
    private static final Pattern DECIMAL_NUM = Pattern.compile("(-?\\d+(?:\\.\\d+)?)");

    private RuleNlAstParser() {}

    static TableDef resolveTargetTable(SchemaModel schema, String prompt, String tableHint) {
        if (schema == null || schema.allTables().isEmpty()) return null;
        String lower = prompt.toLowerCase(Locale.ROOT);

        // 1. Explicit table match in prompt (qualifiedName, sqlName, bare name)
        TableDef bestExplicit = null;
        int bestLen = -1;
        for (TableDef t : schema.allTables()) {
            for (String candidate : List.of(t.id().qualifiedName(), t.id().sqlName(), t.id().name())) {
                String cLower = candidate.toLowerCase(Locale.ROOT);
                if (containsWord(lower, cLower) && cLower.length() > bestLen) {
                    bestExplicit = t;
                    bestLen = cLower.length();
                }
            }
        }
        if (bestExplicit != null) return bestExplicit;

        // 2. Explicit tableHint
        if (tableHint != null && !tableHint.isBlank()) {
            Optional<TableDef> hinted = schema.findTable(tableHint.trim());
            if (hinted.isPresent()) return hinted.get();
        }

        // 3. Infer from unique column reference in prompt
        TableDef byCol = null;
        int matches = 0;
        for (TableDef t : schema.allTables()) {
            for (ColumnDef c : t.columns()) {
                if (containsWord(lower, c.name().toLowerCase(Locale.ROOT))) {
                    byCol = t;
                    matches++;
                    break;
                }
            }
        }
        if (matches == 1) return byCol;

        // 4. Single-table fallback
        return schema.allTables().size() == 1 ? schema.allTables().getFirst() : null;
    }

    static List<ColumnDef> findMentionedColumns(TableDef table, String prompt) {
        if (table == null || prompt == null) return List.of();
        String lower = prompt.toLowerCase(Locale.ROOT);
        Map<Integer, ColumnDef> ordered = new LinkedHashMap<>();
        List<ColumnDef> cols = new ArrayList<>(table.columns());
        cols.sort((a, b) -> Integer.compare(b.name().length(), a.name().length()));
        for (ColumnDef col : cols) {
            String nameLower = col.name().toLowerCase(Locale.ROOT);
            int idx = indexOfWord(lower, nameLower);
            if (idx < 0 && nameLower.contains("_")) {
                idx = indexOfWord(lower, nameLower.replace('_', ' '));
            }
            if (idx >= 0) {
                ordered.putIfAbsent(idx, col);
            }
        }
        return ordered.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(Map.Entry::getValue)
                .toList();
    }

    static HolidayCalendarConfig tryCompileHolidayCalendar(String prompt) {
        String lower = prompt.toLowerCase(Locale.ROOT);
        if (!lower.contains("holiday") && !lower.contains("nyse") && !lower.contains("target2")
                && !lower.contains("us_federal") && !lower.contains("uk_bank")) {
            return null;
        }
        HolidayCalendarConfig hc = new HolidayCalendarConfig();
        List<HolidayCalendarConfig.HolidayPreset> presets = new ArrayList<>();
        if (lower.contains("nyse")) presets.add(HolidayCalendarConfig.HolidayPreset.NYSE);
        if (lower.contains("target2")) presets.add(HolidayCalendarConfig.HolidayPreset.TARGET2);
        if (lower.contains("us_federal") || lower.contains("us federal") || lower.contains("federal")) {
            presets.add(HolidayCalendarConfig.HolidayPreset.US_FEDERAL);
        }
        if (lower.contains("uk_bank") || lower.contains("uk bank")) presets.add(HolidayCalendarConfig.HolidayPreset.UK_BANK);
        hc.setPresets(presets);

        List<String> dates = new ArrayList<>();
        Matcher m = ISO_DATE.matcher(prompt);
        while (m.find()) {
            dates.add(m.group(1));
        }
        if (!dates.isEmpty()) {
            if (lower.contains("exclude")) hc.setExcludeDates(dates);
            else hc.setCustomDates(dates);
        }
        if (presets.isEmpty() && dates.isEmpty()) {
            hc.setPresets(List.of(HolidayCalendarConfig.HolidayPreset.US_FEDERAL));
        }
        return hc;
    }

    static ChaosConfig tryCompileChaos(SchemaModel schema, String prompt) {
        String lower = prompt.toLowerCase(Locale.ROOT);
        if (!lower.contains("chaos") && !lower.contains("fault injection") && !lower.contains("inject fault")) {
            return null;
        }
        ChaosConfig chaos = new ChaosConfig();
        chaos.setEnabled(!lower.contains("disable chaos"));
        Matcher pct = PCT_NUM.matcher(prompt);
        if (pct.find()) {
            double r = Double.parseDouble(pct.group(1)) / 100.0;
            chaos.setRate(Math.clamp(r, 0.0, 0.5));
        } else {
            chaos.setRate(0.05);
        }
        List<ChaosConfig.ChaosMode> modes = new ArrayList<>();
        for (ChaosConfig.ChaosMode mode : ChaosConfig.ChaosMode.values()) {
            String token = mode.name().toLowerCase(Locale.ROOT);
            if (lower.contains(token) || lower.contains(token.replace('_', ' '))) {
                modes.add(mode);
            }
        }
        if (modes.isEmpty()) {
            modes.add(ChaosConfig.ChaosMode.BAD_DATE_FORMAT);
        }
        chaos.setModes(modes);
        List<String> targets = new ArrayList<>();
        for (TableDef t : schema.allTables()) {
            if (containsWord(lower, t.id().name().toLowerCase(Locale.ROOT))
                    || containsWord(lower, t.id().sqlName().toLowerCase(Locale.ROOT))) {
                targets.add(t.id().qualifiedName());
            }
        }
        if (!targets.isEmpty()) chaos.setTargetTables(targets);
        return chaos;
    }

    static SubsetConfig tryCompileSubset(TableDef table, String prompt) {
        String lower = prompt.toLowerCase(Locale.ROOT);
        if (!lower.contains("subset") && !lower.contains("anchor table")) {
            return null;
        }
        if (table == null) return null;
        SubsetConfig sub = new SubsetConfig();
        sub.setEnabled(true);
        sub.setAnchorTable(table.id().qualifiedName());
        Matcher pct = PCT_NUM.matcher(prompt);
        if (pct.find()) {
            sub.setMode(SubsetConfig.SampleMode.PERCENT);
            sub.setPercent(Math.clamp(Double.parseDouble(pct.group(1)), 0.01, 100.0));
        } else {
            Matcher num = INT_NUM.matcher(prompt);
            if (num.find()) {
                sub.setMode(SubsetConfig.SampleMode.ROW_COUNT);
                sub.setRowCount(Math.max(1, Integer.parseInt(num.group(1))));
            }
        }
        if (lower.contains("no downward") || lower.contains("without children")) {
            sub.setIncludeDownward(false);
        }
        return sub;
    }

    static ProjectConfig.AssertionConfig tryCompileAssertion(
            TableDef table, List<ColumnDef> cols, String prompt
    ) {
        String lower = prompt.toLowerCase(Locale.ROOT);
        boolean isAssert = lower.contains("assert") || lower.contains("quality gate")
                || lower.contains("min distinct") || lower.contains("minimum distinct")
                || lower.contains("null rate") || lower.contains("at least") && lower.contains("rows")
                || lower.contains("at most") && lower.contains("rows");
        if (!isAssert || table == null) return null;

        ProjectConfig.AssertionConfig a = new ProjectConfig.AssertionConfig();
        a.setTable(table.id().qualifiedName());
        boolean populated = false;

        Matcher minR = MIN_ROWS.matcher(prompt);
        if (minR.find()) {
            a.setMinRows(Long.parseLong(minR.group(1)));
            populated = true;
        }
        Matcher maxR = MAX_ROWS.matcher(prompt);
        if (maxR.find()) {
            a.setMaxRows(Long.parseLong(maxR.group(1)));
            populated = true;
        }
        Matcher minD = MIN_DISTINCT.matcher(prompt);
        if (minD.find() && !cols.isEmpty()) {
            a.setColumn(cols.getFirst().name());
            a.setMinDistinct(Long.parseLong(minD.group(1)));
            populated = true;
        }
        Matcher maxNull = MAX_NULL_RATE.matcher(prompt);
        if (maxNull.find() && !cols.isEmpty()) {
            double val = Double.parseDouble(maxNull.group(1));
            if (maxNull.group(2) != null || val > 1.0) val /= 100.0;
            a.setColumn(cols.getFirst().name());
            a.setMaxNullRate(Math.clamp(val, 0.0, 1.0));
            populated = true;
        }
        if (!populated) return null;
        a.setName("Assert " + table.id().name() + (a.getColumn() != null ? "." + a.getColumn() : ""));
        return a;
    }

    static BusinessInvariantConfig tryCompileInvariant(
            SchemaModel schema, TableDef table, List<ColumnDef> cols, String prompt
    ) {
        if (table == null) return null;
        String lower = prompt.toLowerCase(Locale.ROOT);

        // Exclusive group / XOR
        if ((lower.contains("mutually exclusive") || lower.contains("either/or") || lower.contains("xor"))
                && cols.size() >= 2) {
            BusinessInvariantConfig inv = new BusinessInvariantConfig();
            inv.setName("Mutually exclusive " + cols.get(0).name() + " / " + cols.get(1).name());
            inv.setType(BusinessInvariantConfig.InvariantType.EXCLUSIVE_GROUP);
            inv.setTable(table.id().qualifiedName());
            inv.setColumns(cols.stream().map(ColumnDef::name).toList());
            inv.setRequired(!lower.contains("at most"));
            return inv;
        }

        // Logical unique
        if ((lower.contains("unique combination") || lower.contains("composite unique") || lower.contains("must be unique"))
                && cols.size() >= 1) {
            BusinessInvariantConfig inv = new BusinessInvariantConfig();
            inv.setName("Logical unique " + String.join("+", cols.stream().map(ColumnDef::name).toList()));
            inv.setType(BusinessInvariantConfig.InvariantType.LOGICAL_UNIQUE);
            inv.setTable(table.id().qualifiedName());
            inv.setColumns(cols.stream().map(ColumnDef::name).toList());
            return inv;
        }

        // Parent-child cardinality
        Matcher cardM = CARD_BOUNDS.matcher(prompt);
        if (cardM.find() && schema.allTables().size() >= 2) {
            int minC = Integer.parseInt(cardM.group(1));
            int maxC = Integer.parseInt(cardM.group(2));
            Optional<ForeignKeyDef> fk = table.foreignKeys().stream().filter(f -> !f.isSelfReference()).findFirst();
            if (fk.isPresent()) {
                BusinessInvariantConfig inv = new BusinessInvariantConfig();
                inv.setName(table.id().name() + " cardinality " + minC + ".." + maxC);
                inv.setType(BusinessInvariantConfig.InvariantType.PARENT_CHILD_CARDINALITY);
                inv.setTable(fk.get().targetTable().qualifiedName());
                inv.setChildTable(table.id().qualifiedName());
                inv.setFkColumns(fk.get().sourceColumns());
                inv.setMinCount(minC);
                inv.setMaxCount(maxC);
                return inv;
            }
        }
        Matcher atLeastM = CARD_AT_LEAST.matcher(prompt);
        if (atLeastM.find() && (lower.contains("have at least") || lower.contains("must have"))) {
            int minC = Integer.parseInt(atLeastM.group(1));
            TableDef child = schema.findTable(atLeastM.group(2)).orElse(null);
            if (child != null && !child.id().equals(table.id())) {
                BusinessInvariantConfig inv = new BusinessInvariantConfig();
                inv.setName(table.id().name() + " has >= " + minC + " " + child.id().name());
                inv.setType(BusinessInvariantConfig.InvariantType.PARENT_CHILD_CARDINALITY);
                inv.setTable(table.id().qualifiedName());
                inv.setChildTable(child.id().qualifiedName());
                inv.setMinCount(minC);
                return inv;
            }
        }

        // Row predicate from comparison expression (e.g. "amount >= 10" or "end_date >= start_date")
        Matcher cmp = COMPARISON.matcher(prompt);
        if (cmp.find() && (lower.contains("invariant") || lower.contains("must") || lower.contains("always")
                || lower.contains("ensure") || lower.contains("require") || lower.contains("check")
                || table.findColumn(cmp.group(3)).isPresent())) {
            String lhs = cmp.group(1);
            String op = "=".equals(cmp.group(2)) ? "==" : cmp.group(2);
            String rhs = cmp.group(3);
            Optional<ColumnDef> lhsCol = table.findColumn(lhs);
            if (lhsCol.isPresent()) {
                String rhsExpr;
                Optional<ColumnDef> rhsCol = table.findColumn(rhs);
                if (rhsCol.isPresent()) {
                    rhsExpr = "#row['" + rhsCol.get().name() + "']";
                } else if (rhs.startsWith("'") || rhs.startsWith("\"") || isNumberLiteral(rhs)) {
                    rhsExpr = rhs.replace('"', '\'');
                } else {
                    rhsExpr = "'" + rhs + "'";
                }
                String expr = "#row['" + lhsCol.get().name() + "'] " + op + " " + rhsExpr;
                BusinessInvariantConfig inv = new BusinessInvariantConfig();
                inv.setName("Check " + lhsCol.get().name() + " " + op + " " + rhs);
                inv.setType(BusinessInvariantConfig.InvariantType.ROW_PREDICATE);
                inv.setTable(table.id().qualifiedName());
                inv.setExpression(expr);
                return inv;
            }
        }
        return null;
    }

    static ColumnRuleConfig tryCompileColumnRule(TableDef table, List<ColumnDef> cols, String prompt) {
        if (table == null || cols.isEmpty()) return null;
        ColumnDef col = cols.getFirst();
        String lower = prompt.toLowerCase(Locale.ROOT);
        ColumnRuleConfig rule = new ColumnRuleConfig();
        boolean matched = false;

        // Weighted / enum code set
        Matcher wm = WEIGHTED_TOKEN.matcher(prompt);
        List<ColumnRuleConfig.WeightedValue> weighted = new ArrayList<>();
        while (wm.find()) {
            String val = wm.group(1).trim();
            int weight = Math.max(1, Integer.parseInt(wm.group(2)));
            weighted.add(new ColumnRuleConfig.WeightedValue(val, weight));
        }
        if (!weighted.isEmpty()) {
            rule.setType(GeneratorType.CODE_SET);
            rule.setValues(weighted);
            matched = true;
        }

        // Relative date: "N to M days after <col>"
        if (!matched) {
            Matcher relM = RELATIVE_DAYS.matcher(prompt);
            if (relM.find() && isTemporal(col.logicalType())) {
                String anchor = relM.group(3);
                Optional<ColumnDef> anchorCol = table.findColumn(anchor);
                if (anchorCol.isPresent() || anchor.toLowerCase(Locale.ROOT).startsWith("parent.")) {
                    rule.setType(GeneratorType.RELATIVE_DATE);
                    rule.setAfterColumn(anchorCol.map(ColumnDef::name).orElse(anchor));
                    rule.setMinDays(Integer.parseInt(relM.group(1)));
                    rule.setMaxDays(Integer.parseInt(relM.group(2)));
                    matched = true;
                }
            }
        }

        // Date range
        if (!matched && isTemporal(col.logicalType())) {
            Matcher dm = DATE_BETWEEN.matcher(prompt);
            if (dm.find()) {
                rule.setType(GeneratorType.RANGE);
                rule.setStartDate(dm.group(1));
                rule.setEndDate(dm.group(2));
                if (lower.contains("business day") || lower.contains("weekday")) {
                    rule.setBusinessDaysOnly(true);
                }
                matched = true;
            }
        }

        // Numeric range & distribution
        if (!matched && isNumeric(col.logicalType())) {
            Matcher nm = NUMBER_BETWEEN.matcher(prompt);
            if (nm.find()) {
                rule.setType(GeneratorType.RANGE);
                rule.setMin(new BigDecimal(nm.group(1)));
                rule.setMax(new BigDecimal(nm.group(2)));
                matched = true;
            }
            for (String dist : List.of("LOG_NORMAL", "NORMAL", "POISSON", "NEGATIVE_BINOMIAL", "PARETO", "EXPONENTIAL", "BETA", "UNIFORM")) {
                if (lower.contains(dist.toLowerCase(Locale.ROOT)) || lower.contains(dist.toLowerCase(Locale.ROOT).replace('_', ' '))) {
                    if (rule.getType() == null) rule.setType(GeneratorType.RANGE);
                    rule.setDistribution(dist);
                    matched = true;
                    break;
                }
            }
        }

        // Pattern / Regex
        if (!matched) {
            Matcher pm = PATTERN_MASK.matcher(prompt);
            if (pm.find()) {
                rule.setType(GeneratorType.PATTERN);
                rule.setMask(pm.group(1));
                matched = true;
            } else {
                Matcher rm = REGEX_PAT.matcher(prompt);
                if (rm.find()) {
                    rule.setType(GeneratorType.REGEX);
                    rule.setRegex(rm.group(1));
                    matched = true;
                }
            }
        }

        // Null rate / uniqueness modifier
        Matcher nullM = NULL_RATE_PCT.matcher(prompt);
        if (nullM.find()) {
            double pct = Double.parseDouble(nullM.group(1)) / 100.0;
            rule.setNullRate(Math.clamp(pct, 0.0, 1.0));
            if (rule.getType() == null) rule.setType(GeneratorType.AUTO);
            matched = true;
        }
        if (lower.contains("unique") && !lower.contains("combination")) {
            rule.setUnique(true);
            if (rule.getType() == null) rule.setType(GeneratorType.AUTO);
            matched = true;
        }

        return matched ? rule : null;
    }

    static ColumnDef findNumericCol(TableDef table, String... preferred) {
        for (String p : preferred) {
            Optional<ColumnDef> c = table.findColumn(p);
            if (c.isPresent() && isNumeric(c.get().logicalType())) return c.get();
        }
        return table.columns().stream().filter(c -> isNumeric(c.logicalType())).findFirst().orElse(null);
    }

    static ColumnDef findColumnMatching(TableDef table, List<ColumnDef> preferred, String... names) {
        for (String name : names) {
            for (ColumnDef c : preferred) {
                if (c.name().equalsIgnoreCase(name)) return c;
            }
            Optional<ColumnDef> found = table.findColumn(name);
            if (found.isPresent()) return found.get();
        }
        return null;
    }

    private static boolean containsWord(String text, String word) {
        return indexOfWord(text, word) >= 0;
    }

    private static int indexOfWord(String text, String word) {
        int from = 0;
        while (true) {
            int idx = text.indexOf(word, from);
            if (idx < 0) return -1;
            boolean leftOk = idx == 0 || !isIdentChar(text.charAt(idx - 1));
            int end = idx + word.length();
            boolean rightOk = end >= text.length() || !isIdentChar(text.charAt(end));
            if (leftOk && rightOk) return idx;
            from = idx + 1;
        }
    }

    private static boolean isIdentChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    static boolean isNumeric(LogicalType lt) {
        return lt == LogicalType.INTEGER || lt == LogicalType.BIGINT
                || lt == LogicalType.DECIMAL || lt == LogicalType.DOUBLE;
    }

    static boolean isTemporal(LogicalType lt) {
        return lt == LogicalType.DATE || lt == LogicalType.TIMESTAMP;
    }

    private static boolean isNumberLiteral(String s) {
        try {
            new BigDecimal(s);
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }
}
