package dev.sdg.core.generator;

import dev.sdg.core.config.ExclusiveGroupConfig;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.TableDef;

import java.util.*;
import java.util.random.RandomGenerator;

/**
 * Enforces row-level XOR mutual exclusivity across configured {@link ExclusiveGroupConfig}s,
 * seamlessly supporting both regular nullable columns and exclusive-arc foreign keys.
 */
final class ExclusiveGroupEnforcer {

    record Selection(
            Set<String> suppressedColumnsUpper,
            Set<String> requiredNonNullColumnsUpper
    ) {
        static final Selection EMPTY = new Selection(Set.of(), Set.of());

        boolean isSuppressed(String columnName) {
            return !suppressedColumnsUpper.isEmpty()
                    && columnName != null
                    && suppressedColumnsUpper.contains(columnName.toUpperCase(Locale.ROOT));
        }

        boolean isRequiredNonNull(String columnName) {
            return !requiredNonNullColumnsUpper.isEmpty()
                    && columnName != null
                    && requiredNonNullColumnsUpper.contains(columnName.toUpperCase(Locale.ROOT));
        }
    }

    private ExclusiveGroupEnforcer() {}

    static Selection selectForRow(TableDef table, List<ExclusiveGroupConfig> groups, RandomGenerator rng) {
        if (groups == null || groups.isEmpty()) return Selection.EMPTY;
        Set<String> suppressed = new HashSet<>();
        Set<String> requiredNonNull = new HashSet<>();

        for (ExclusiveGroupConfig group : groups) {
            List<String> cols = group.getColumns();
            if (cols.size() < 2) continue;

            // Optional group (required=false) may occasionally leave all branches NULL (20% chance)
            int winnerIdx;
            if (!group.isRequired() && rng.nextDouble() < 0.20) {
                winnerIdx = -1;
            } else {
                winnerIdx = pickWeightedIndex(cols.size(), group.getWeights(), rng);
            }

            for (int i = 0; i < cols.size(); i++) {
                String canonical = table.findColumn(cols.get(i))
                        .map(ColumnDef::name)
                        .orElse(cols.get(i));
                String upper = canonical.toUpperCase(Locale.ROOT);
                if (i == winnerIdx) {
                    requiredNonNull.add(upper);
                } else {
                    suppressed.add(upper);
                }
            }
        }
        return new Selection(suppressed, requiredNonNull);
    }

    private static int pickWeightedIndex(int size, List<Integer> weights, RandomGenerator rng) {
        if (weights == null || weights.size() != size) {
            return rng.nextInt(size);
        }
        int total = 0;
        for (Integer w : weights) {
            total += Math.max(1, w == null ? 1 : w);
        }
        int roll = rng.nextInt(total);
        int acc = 0;
        for (int i = 0; i < size; i++) {
            Integer w = weights.get(i);
            acc += Math.max(1, w == null ? 1 : w);
            if (roll < acc) return i;
        }
        return size - 1;
    }

    /** Lightweight O(groups) streaming counter emitting informational XOR branch-share summaries. */
    static final class SummaryTracker {
        private record GroupAcc(String label, List<String> cols, boolean required, long[] branchHits, long[] allNullAndTotal) {}

        private static final SummaryTracker EMPTY = new SummaryTracker(List.of());
        private final List<GroupAcc> groups;

        private SummaryTracker(List<GroupAcc> groups) { this.groups = groups; }

        static SummaryTracker create(TableDef table, List<ExclusiveGroupConfig> configs) {
            if (configs == null || configs.isEmpty()) return EMPTY;
            List<GroupAcc> list = new ArrayList<>();
            for (int i = 0; i < configs.size(); i++) {
                ExclusiveGroupConfig g = configs.get(i);
                if (g == null || g.getColumns().size() < 2) continue;
                List<String> cols = g.getColumns().stream()
                        .map(c -> table.findColumn(c).map(ColumnDef::name).orElse(c))
                        .toList();
                String label = (g.getName() != null && !g.getName().isBlank()) ? g.getName() : "Either / Or #" + (i + 1);
                list.add(new GroupAcc(label, cols, g.isRequired(), new long[cols.size()], new long[3])); // [allNull, total, violations]
            }
            return list.isEmpty() ? EMPTY : new SummaryTracker(list);
        }

        void recordCommitted(Map<String, Object> rowValues) {
            if (groups.isEmpty()) return;
            for (GroupAcc ga : groups) {
                ga.allNullAndTotal()[1]++;
                int nonNull = 0;
                int hitIdx = -1;
                for (int i = 0; i < ga.cols().size(); i++) {
                    if (rowValues.get(ga.cols().get(i)) != null) {
                        nonNull++;
                        hitIdx = i;
                    }
                }
                if (nonNull == 1) ga.branchHits()[hitIdx]++;
                else if (nonNull == 0) {
                    ga.allNullAndTotal()[0]++;
                    if (ga.required()) ga.allNullAndTotal()[2]++;
                } else {
                    ga.allNullAndTotal()[2]++;
                }
            }
        }

        void emitTo(String tableName, dev.sdg.core.stats.StatisticalFidelityMonitor monitor) {
            if (groups.isEmpty() || monitor == null) return;
            for (GroupAcc ga : groups) {
                long total = ga.allNullAndTotal()[1];
                if (total == 0) continue;
                String target = (ga.required() ? "Exactly 1 of " : "At most 1 of ") + String.join(" / ", ga.cols());
                StringBuilder obs = new StringBuilder();
                for (int i = 0; i < ga.cols().size(); i++) {
                    if (i > 0) obs.append(", ");
                    obs.append(ga.cols().get(i)).append(' ').append(Math.round((ga.branchHits()[i] * 100.0) / total)).append('%');
                }
                if (!ga.required() && ga.allNullAndTotal()[0] > 0) {
                    obs.append(", all NULL ").append(Math.round((ga.allNullAndTotal()[0] * 100.0) / total)).append('%');
                }
                long violations = ga.allNullAndTotal()[2];
                if (violations > 0) {
                    obs.append(" (").append(violations).append(" violation(s))");
                    monitor.addRuleFidelity(new dev.sdg.core.stats.StatisticalFidelityMonitor.RuleFidelity(
                            tableName, "XOR_SPLIT", ga.label(), target, obs.toString(), total, 0.0, "DRIFT"));
                } else {
                    monitor.addRuleFidelity(new dev.sdg.core.stats.StatisticalFidelityMonitor.RuleFidelity(
                            tableName, "XOR_SPLIT", ga.label(), target, obs.toString(), total, null, "INFO"));
                }
            }
        }
    }
}
