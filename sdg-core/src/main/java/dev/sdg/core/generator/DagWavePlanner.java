package dev.sdg.core.generator;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableConfig;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.TableId;

import java.util.*;

/**
 * Partitions a topologically sorted {@link TablePlan} list into contiguous parallelizable waves
 * where no table in a wave depends on any earlier table in the same wave via active or polymorphic
 * foreign keys, preserving exact deterministic generation order when results are replayed.
 */
public final class DagWavePlanner {

    private DagWavePlanner() {}

    public record Wave(int startStepIndex, List<TablePlan> tables) {}

    public static List<Wave> partition(List<TablePlan> insertOrder, ProjectConfig config) {
        if (insertOrder == null || insertOrder.isEmpty()) return List.of();
        List<Wave> waves = new ArrayList<>();
        Set<TableId> currentWaveIds = new HashSet<>();
        List<TablePlan> current = new ArrayList<>();
        int startIdx = 0;

        for (int i = 0; i < insertOrder.size(); i++) {
            TablePlan tp = insertOrder.get(i);
            boolean dependsOnCurrentWave = false;
            for (ForeignKeyDef fk : tp.activeForeignKeys()) {
                if (currentWaveIds.contains(fk.targetTable())) {
                    dependsOnCurrentWave = true;
                    break;
                }
            }
            if (!dependsOnCurrentWave && config != null) {
                TableConfig tc = config.findTableConfig(tp.table().id()).orElse(null);
                if (tc != null) {
                    for (TableConfig.PolymorphicForeignKeyConfig pfk : tc.getPolymorphicForeignKeys()) {
                        for (TableId wid : currentWaveIds) {
                            if (pfk.getTargets().values().stream()
                                    .anyMatch(t -> t != null && t.getTable() != null
                                            && t.getTable().equalsIgnoreCase(wid.qualifiedName()))) {
                                dependsOnCurrentWave = true;
                                break;
                            }
                        }
                        if (dependsOnCurrentWave) break;
                    }
                }
            }

            if (dependsOnCurrentWave && !current.isEmpty()) {
                waves.add(new Wave(startIdx, List.copyOf(current)));
                current.clear();
                currentWaveIds.clear();
                startIdx = i;
            }
            current.add(tp);
            currentWaveIds.add(tp.table().id());
        }
        if (!current.isEmpty()) {
            waves.add(new Wave(startIdx, List.copyOf(current)));
        }
        return waves;
    }
}
