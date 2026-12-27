package dev.sdg.core.schema;

import dev.sdg.core.config.BusinessInvariantConfig;
import dev.sdg.core.config.CategoricalDependencyConfig;
import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.ExclusiveGroupConfig;
import dev.sdg.core.config.GeneratorType;
import dev.sdg.core.config.LinkedColumnsConfig;
import dev.sdg.core.config.LogicalUniqueKeyConfig;
import dev.sdg.core.config.NullGroupConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ProjectConfigLoader;
import dev.sdg.core.config.SiblingSplitConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.config.TimeSeriesDriftConfig;
import dev.sdg.core.config.ValidationIssue;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.schema.SchemaDriftAnalyzer.HealResult;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Non-destructive draft-only schema drift remediator and unified diff generator.
 * Extracted from {@link SchemaDriftAnalyzer} to keep drift analysis and healing modular.
 */
public final class SchemaDriftHealer {

    private static final ProjectConfigLoader CONFIG_LOADER = new ProjectConfigLoader();

    public record HealWithPatchResult(
            HealResult healResult,
            String healedYaml,
            String diffPatch
    ) {}

    private SchemaDriftHealer() {}

    /**
     * Safely heals orphaned or schema-incompatible rules on a deep copy of {@code draft} against
     * {@code current}. Never mutates the caller's instance or persisted workspace.
     */
    public static HealResult autoHeal(SchemaModel current, ProjectConfig draft) {
        Objects.requireNonNull(current, "current schema must not be null");
        Objects.requireNonNull(draft, "draft config must not be null");

        ProjectConfig copy = CONFIG_LOADER.parseYaml(CONFIG_LOADER.toYaml(draft));
        List<String> actions = new ArrayList<>();

        Iterator<Map.Entry<String, TableConfig>> tableIt = copy.getTables().entrySet().iterator();
        while (tableIt.hasNext()) {
            Map.Entry<String, TableConfig> entry = tableIt.next();
            String tableKey = entry.getKey();
            TableConfig tc = entry.getValue();
            TableDef table = resolveTable(current, tableKey);
            if (table == null) {
                tableIt.remove();
                actions.add("Removed configuration for missing table " + tableKey);
                continue;
            }
            if (tc == null) continue;

            healColumnRules(tableKey, tc, table, actions);
            healLinkedColumns(tableKey, tc, table, actions);
            healNullGroups(tableKey, tc, table, actions);
            healTimeSeries(tableKey, tc, table, actions);
            healCategoricalDeps(tableKey, tc, table, actions);
            healExclusiveGroups(tableKey, tc, table, actions);
            healLogicalUniqueKeys(tableKey, tc, table, actions);
            healSiblingSplits(tableKey, tc, table, actions);
        }

        pruneMasking(current, copy, actions);
        pruneLogicalForeignKeys(current, copy, actions);
        pruneInvariants(current, copy, actions);

        List<ValidationIssue> remaining = CONFIG_LOADER.validateDetailed(current, copy);
        return new HealResult(copy, actions, remaining);
    }

    /**
     * Runs {@link #autoHeal(SchemaModel, ProjectConfig)}, serializes the healed YAML, and generates
     * a unified diff patch against {@code originalYaml}.
     */
    public static HealWithPatchResult autoHealWithPatch(
            SchemaModel current,
            ProjectConfig draft,
            String originalYaml,
            String fileLabel
    ) {
        HealResult healResult = autoHeal(current, draft);
        String baseYaml = originalYaml != null ? originalYaml : CONFIG_LOADER.toYaml(draft);
        String healedYaml = healResult.actionsTaken().isEmpty()
                ? baseYaml
                : CONFIG_LOADER.toYaml(healResult.healedConfig());
        String label = (fileLabel == null || fileLabel.isBlank()) ? "sdg-project.yaml" : fileLabel.trim();
        String patch = generateUnifiedDiff(baseYaml, healedYaml, label);
        return new HealWithPatchResult(healResult, healedYaml, patch);
    }

    /**
     * Produces a standard unified diff ({@code --- a/<label> / +++ b/<label>}) between two texts,
     * or an empty string if the normalized line contents are identical.
     */
    public static String generateUnifiedDiff(String originalText, String updatedText, String fileLabel) {
        List<String> origLines = splitLines(originalText);
        List<String> nextLines = splitLines(updatedText);
        if (origLines.equals(nextLines)) {
            return "";
        }

        int m = origLines.size();
        int n = nextLines.size();
        int[][] lcs = new int[m + 1][n + 1];
        for (int i = m - 1; i >= 0; i--) {
            for (int j = n - 1; j >= 0; j--) {
                if (origLines.get(i).equals(nextLines.get(j))) {
                    lcs[i][j] = lcs[i + 1][j + 1] + 1;
                } else {
                    lcs[i][j] = Math.max(lcs[i + 1][j], lcs[i][j + 1]);
                }
            }
        }

        record DiffLine(char op, String text, int origLine, int nextLine) {}
        List<DiffLine> ops = new ArrayList<>();
        int i = 0;
        int j = 0;
        while (i < m && j < n) {
            if (origLines.get(i).equals(nextLines.get(j))) {
                ops.add(new DiffLine(' ', origLines.get(i), i + 1, j + 1));
                i++;
                j++;
            } else if (lcs[i + 1][j] >= lcs[i][j + 1]) {
                ops.add(new DiffLine('-', origLines.get(i), i + 1, j + 1));
                i++;
            } else {
                ops.add(new DiffLine('+', nextLines.get(j), i + 1, j + 1));
                j++;
            }
        }
        while (i < m) {
            ops.add(new DiffLine('-', origLines.get(i), i + 1, j + 1));
            i++;
        }
        while (j < n) {
            ops.add(new DiffLine('+', nextLines.get(j), i + 1, j + 1));
            j++;
        }

        String label = (fileLabel == null || fileLabel.isBlank()) ? "sdg-project.yaml" : fileLabel.trim();
        StringBuilder sb = new StringBuilder();
        sb.append("--- a/").append(label).append('\n');
        sb.append("+++ b/").append(label).append('\n');

        final int context = 3;
        int idx = 0;
        while (idx < ops.size()) {
            if (ops.get(idx).op() == ' ') {
                idx++;
                continue;
            }
            int hunkStart = Math.max(0, idx - context);
            int hunkEnd = idx;
            while (hunkEnd < ops.size()) {
                if (ops.get(hunkEnd).op() != ' ') {
                    hunkEnd++;
                    continue;
                }
                int lookAhead = hunkEnd;
                while (lookAhead < ops.size() && lookAhead - hunkEnd <= context * 2 && ops.get(lookAhead).op() == ' ') {
                    lookAhead++;
                }
                if (lookAhead < ops.size() && ops.get(lookAhead).op() != ' ') {
                    hunkEnd = lookAhead + 1;
                } else {
                    hunkEnd = Math.min(ops.size(), hunkEnd + context);
                    break;
                }
            }

            int origStart = ops.get(hunkStart).origLine();
            int nextStart = ops.get(hunkStart).nextLine();
            int origCount = 0;
            int nextCount = 0;
            for (int k = hunkStart; k < hunkEnd; k++) {
                char op = ops.get(k).op();
                if (op == ' ' || op == '-') origCount++;
                if (op == ' ' || op == '+') nextCount++;
            }
            sb.append("@@ -").append(origCount == 0 ? Math.max(0, origStart - 1) : origStart)
                    .append(',').append(origCount)
                    .append(" +").append(nextCount == 0 ? Math.max(0, nextStart - 1) : nextStart)
                    .append(',').append(nextCount).append(" @@\n");
            for (int k = hunkStart; k < hunkEnd; k++) {
                DiffLine dl = ops.get(k);
                sb.append(dl.op()).append(dl.text()).append('\n');
            }
            idx = hunkEnd;
        }
        return sb.toString();
    }

    private static List<String> splitLines(String text) {
        if (text == null || text.isEmpty()) return List.of();
        String normalized = text.replace("\r\n", "\n");
        if (normalized.endsWith("\n")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return Arrays.asList(normalized.split("\n", -1));
    }

    private static void healColumnRules(String tableKey, TableConfig tc, TableDef table, List<String> actions) {
        Iterator<Map.Entry<String, ColumnRuleConfig>> colIt = tc.getColumns().entrySet().iterator();
        while (colIt.hasNext()) {
            Map.Entry<String, ColumnRuleConfig> ce = colIt.next();
            String colKey = ce.getKey();
            ColumnRuleConfig rule = ce.getValue();
            Optional<ColumnDef> maybeCol = table.findColumn(colKey);
            if (maybeCol.isEmpty()) {
                colIt.remove();
                actions.add("Removed orphaned column rule " + tableKey + "." + colKey);
                continue;
            }
            ColumnDef col = maybeCol.get();
            if (!col.nullable() && rule.getNullRate() != null && rule.getNullRate() > 0.0) {
                rule.setNullRate(0.0);
                actions.add("Reset nullRate to 0 on NOT NULL column " + tableKey + "." + colKey);
            }
            if (rule.getType() == GeneratorType.RANGE) {
                boolean hasNumBounds = rule.getMin() != null || rule.getMax() != null;
                boolean hasDateBounds = rule.getStartDate() != null || rule.getEndDate() != null;
                if (hasNumBounds && !isNumeric(col.logicalType()) && !isTemporal(col.logicalType())) {
                    colIt.remove();
                    actions.add("Removed incompatible numeric RANGE rule on " + tableKey + "." + colKey
                            + " (now " + col.logicalType() + ")");
                } else if (hasDateBounds && !hasNumBounds && !isTemporal(col.logicalType())
                        && col.logicalType() != LogicalType.STRING && col.logicalType() != LogicalType.INTEGER) {
                    colIt.remove();
                    actions.add("Removed incompatible date RANGE rule on " + tableKey + "." + colKey
                            + " (now " + col.logicalType() + ")");
                }
            }
        }
    }

    private static void healLinkedColumns(String tableKey, TableConfig tc, TableDef table, List<String> actions) {
        if (tc.getLinkedColumns().isEmpty()) return;
        List<LinkedColumnsConfig> next = new ArrayList<>();
        for (LinkedColumnsConfig g : tc.getLinkedColumns()) {
            List<String> kept = g.getColumns().stream()
                    .filter(c -> table.findColumn(c)
                            .map(cd -> isNumeric(cd.logicalType()) || isTemporal(cd.logicalType()))
                            .orElse(false))
                    .toList();
            Set<String> keptUp = new HashSet<>();
            for (String c : kept) keptUp.add(c.toUpperCase(Locale.ROOT));
            List<LinkedColumnsConfig.CorrelationPair> keptPairs = g.getCorrelations().stream()
                    .filter(p -> (LinkedColumnsConfig.isParentRef(p.getColumnA()) || keptUp.contains(p.getColumnA().toUpperCase(Locale.ROOT)))
                            && (LinkedColumnsConfig.isParentRef(p.getColumnB()) || keptUp.contains(p.getColumnB().toUpperCase(Locale.ROOT))))
                    .toList();
            Set<String> parentRefs = new LinkedHashSet<>();
            for (String p : g.getParentColumns()) {
                if (p != null && !p.isBlank()) parentRefs.add(p.trim().toLowerCase(Locale.ROOT));
            }
            for (LinkedColumnsConfig.CorrelationPair p : keptPairs) {
                if (LinkedColumnsConfig.isParentRef(p.getColumnA())) parentRefs.add(p.getColumnA().trim().toLowerCase(Locale.ROOT));
                if (LinkedColumnsConfig.isParentRef(p.getColumnB())) parentRefs.add(p.getColumnB().trim().toLowerCase(Locale.ROOT));
            }
            int totalVars = kept.size() + parentRefs.size();
            if (!kept.isEmpty() && totalVars >= 2) {
                if (kept.size() != g.getColumns().size() || keptPairs.size() != g.getCorrelations().size()) {
                    g.setColumns(kept);
                    g.setCorrelations(keptPairs);
                    actions.add("Pruned missing/non-numeric columns from linked group '" + label(g.getName(), "group") + "' on " + tableKey);
                }
                next.add(g);
            } else {
                actions.add("Removed invalid linked-columns group '" + label(g.getName(), "group") + "' on " + tableKey);
            }
        }
        tc.setLinkedColumns(next);
    }

    private static void healNullGroups(String tableKey, TableConfig tc, TableDef table, List<String> actions) {
        if (tc.getNullGroups().isEmpty()) return;
        List<NullGroupConfig> next = new ArrayList<>();
        for (NullGroupConfig g : tc.getNullGroups()) {
            List<String> kept = g.getColumns().stream()
                    .filter(c -> table.findColumn(c).map(ColumnDef::nullable).orElse(false))
                    .toList();
            if (kept.size() >= 2) {
                if (kept.size() != g.getColumns().size()) {
                    g.setColumns(kept);
                    actions.add("Pruned missing/NOT NULL columns from blank-together group '" + label(g.getName(), "group") + "' on " + tableKey);
                }
                next.add(g);
            } else {
                actions.add("Removed blank-together group '" + label(g.getName(), "group") + "' on " + tableKey + " (< 2 nullable columns left)");
            }
        }
        tc.setNullGroups(next);
    }

    private static void healTimeSeries(String tableKey, TableConfig tc, TableDef table, List<String> actions) {
        if (tc.getTimeSeriesDrifts().isEmpty()) return;
        List<TimeSeriesDriftConfig> next = new ArrayList<>();
        for (TimeSeriesDriftConfig ts : tc.getTimeSeriesDrifts()) {
            boolean colOk = ts.getColumn() != null && table.findColumn(ts.getColumn()).map(cd -> isNumeric(cd.logicalType())).orElse(false);
            boolean partOk = ts.getPartitionBy() == null || ts.getPartitionBy().isBlank()
                    || ts.getPartitionBy().toLowerCase(Locale.ROOT).startsWith("parent.")
                    || table.findColumn(ts.getPartitionBy()).isPresent();
            if (colOk && partOk) {
                next.add(ts);
            } else {
                actions.add("Removed invalid time-series drift '" + label(ts.getName(), ts.getColumn()) + "' on " + tableKey);
            }
        }
        tc.setTimeSeriesDrifts(next);
    }

    private static void healCategoricalDeps(String tableKey, TableConfig tc, TableDef table, List<String> actions) {
        if (tc.getCategoricalDependencies().isEmpty()) return;
        List<CategoricalDependencyConfig> next = new ArrayList<>();
        for (CategoricalDependencyConfig cd : tc.getCategoricalDependencies()) {
            boolean tgtOk = cd.getTargetColumn() != null && table.findColumn(cd.getTargetColumn()).isPresent();
            boolean givenOk = !cd.getGivenColumns().isEmpty() && cd.getGivenColumns().stream()
                    .allMatch(g -> LinkedColumnsConfig.isParentRef(g) || table.findColumn(g).isPresent());
            if (tgtOk && givenOk) {
                next.add(cd);
            } else {
                actions.add("Removed invalid category dependency '" + label(cd.getName(), cd.getTargetColumn()) + "' on " + tableKey);
            }
        }
        tc.setCategoricalDependencies(next);
    }

    private static void healExclusiveGroups(String tableKey, TableConfig tc, TableDef table, List<String> actions) {
        if (tc.getExclusiveGroups().isEmpty()) return;
        List<ExclusiveGroupConfig> next = new ArrayList<>();
        for (ExclusiveGroupConfig g : tc.getExclusiveGroups()) {
            List<String> kept = g.getColumns().stream()
                    .filter(c -> table.findColumn(c).map(ColumnDef::nullable).orElse(false))
                    .toList();
            if (kept.size() >= 2) {
                if (kept.size() != g.getColumns().size()) {
                    g.setColumns(kept);
                    g.setWeights(new ArrayList<>());
                    actions.add("Pruned missing/NOT NULL columns from Either/Or group '" + label(g.getName(), "group") + "' on " + tableKey);
                }
                next.add(g);
            } else {
                actions.add("Removed Either/Or group '" + label(g.getName(), "group") + "' on " + tableKey + " (< 2 nullable columns left)");
            }
        }
        tc.setExclusiveGroups(next);
    }

    private static void healLogicalUniqueKeys(String tableKey, TableConfig tc, TableDef table, List<String> actions) {
        if (tc.getLogicalUniqueKeys().isEmpty()) return;
        List<LogicalUniqueKeyConfig> next = new ArrayList<>();
        for (LogicalUniqueKeyConfig u : tc.getLogicalUniqueKeys()) {
            List<String> kept = u.getColumns().stream()
                    .filter(c -> table.findColumn(c).isPresent())
                    .toList();
            if (!kept.isEmpty()) {
                if (kept.size() != u.getColumns().size()) {
                    u.setColumns(kept);
                    actions.add("Pruned missing columns from logical unique key '" + label(u.getName(), "key") + "' on " + tableKey);
                }
                next.add(u);
            } else {
                actions.add("Removed empty logical unique key '" + label(u.getName(), "key") + "' on " + tableKey);
            }
        }
        tc.setLogicalUniqueKeys(next);
    }

    private static void healSiblingSplits(String tableKey, TableConfig tc, TableDef table, List<String> actions) {
        if (tc.getSiblingSplits().isEmpty()) return;
        List<SiblingSplitConfig> next = new ArrayList<>();
        for (SiblingSplitConfig s : tc.getSiblingSplits()) {
            boolean colOk = s.getColumn() != null && table.findColumn(s.getColumn()).isPresent();
            if (colOk) next.add(s);
            else actions.add("Removed orphaned sibling split '" + label(s.getName(), s.getColumn()) + "' on " + tableKey);
        }
        tc.setSiblingSplits(next);
    }

    private static void pruneMasking(SchemaModel current, ProjectConfig copy, List<String> actions) {
        if (copy.getMasking() == null || copy.getMasking().getTables() == null) return;
        Iterator<Map.Entry<String, Map<String, DataMasker.MaskStrategy>>> mt =
                copy.getMasking().getTables().entrySet().iterator();
        while (mt.hasNext()) {
            Map.Entry<String, Map<String, DataMasker.MaskStrategy>> e = mt.next();
            TableDef t = resolveTable(current, e.getKey());
            if (t == null) {
                mt.remove();
                actions.add("Removed masking policy for missing table " + e.getKey());
            } else {
                e.getValue().keySet().removeIf(c -> t.findColumn(c).isEmpty());
            }
        }
    }

    private static void pruneLogicalForeignKeys(SchemaModel current, ProjectConfig copy, List<String> actions) {
        if (copy.getLogicalForeignKeys() == null || copy.getLogicalForeignKeys().isEmpty()) return;
        List<ProjectConfig.LogicalForeignKeyConfig> keptLfks = new ArrayList<>();
        for (ProjectConfig.LogicalForeignKeyConfig lfk : copy.getLogicalForeignKeys()) {
            TableDef src = resolveTable(current, lfk.getSourceTable());
            TableDef tgt = resolveTable(current, lfk.getTargetTable());
            boolean ok = src != null && tgt != null
                    && lfk.getSourceColumns().stream().allMatch(c -> src.findColumn(c).isPresent())
                    && lfk.getTargetColumns().stream().allMatch(c -> tgt.findColumn(c).isPresent());
            if (ok) keptLfks.add(lfk);
            else actions.add("Removed logical FK '" + label(lfk.getName(), lfk.getSourceTable()) + "' referencing missing table/column");
        }
        copy.setLogicalForeignKeys(keptLfks);
    }

    private static void pruneInvariants(SchemaModel current, ProjectConfig copy, List<String> actions) {
        if (copy.getInvariants().isEmpty()) return;
        List<BusinessInvariantConfig> keptInv = new ArrayList<>();
        for (BusinessInvariantConfig inv : copy.getInvariants()) {
            boolean tOk = inv.getTable() == null || resolveTable(current, inv.getTable()) != null;
            boolean cOk = inv.getChildTable() == null || resolveTable(current, inv.getChildTable()) != null;
            if (tOk && cOk) keptInv.add(inv);
            else actions.add("Removed invariant '" + label(inv.getName(), inv.getType().name()) + "' referencing missing table");
        }
        copy.setInvariants(keptInv);
    }

    static TableDef resolveTable(SchemaModel schema, String key) {
        if (schema == null || key == null) return null;
        return schema.findTable(key).orElseGet(() -> schema.allTables().stream()
                .filter(t -> t.id().qualifiedName().equalsIgnoreCase(key)
                        || t.id().sqlName().equalsIgnoreCase(key)
                        || t.id().name().equalsIgnoreCase(key))
                .findFirst().orElse(null));
    }

    static String label(String name, String fallback) {
        return (name != null && !name.isBlank()) ? name : (fallback != null ? fallback : "rule");
    }

    static boolean isNumeric(LogicalType lt) {
        return lt == LogicalType.INTEGER || lt == LogicalType.BIGINT
                || lt == LogicalType.DECIMAL || lt == LogicalType.DOUBLE;
    }

    static boolean isTemporal(LogicalType lt) {
        return lt == LogicalType.DATE || lt == LogicalType.TIMESTAMP;
    }
}
