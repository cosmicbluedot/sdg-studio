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
            return columnName != null && suppressedColumnsUpper.contains(columnName.toUpperCase(Locale.ROOT));
        }

        boolean isRequiredNonNull(String columnName) {
            return columnName != null && requiredNonNullColumnsUpper.contains(columnName.toUpperCase(Locale.ROOT));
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
}
