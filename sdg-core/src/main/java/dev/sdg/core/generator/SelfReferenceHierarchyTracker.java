package dev.sdg.core.generator;

import dev.sdg.core.config.SelfRefHierarchyConfig;

import java.util.ArrayList;
import java.util.List;
import java.util.random.RandomGenerator;

/**
 * O(1)-per-row hierarchy depth tracker for self-referencing foreign keys (e.g. {@code manager_id},
 * {@code parent_category_id}), guaranteeing acyclic trees whose depth never exceeds {@code maxDepth}.
 */
final class SelfReferenceHierarchyTracker {

    private final int maxDepth;
    private final double rootRate;
    private final List<Integer> depths = new ArrayList<>();
    private final List<Integer> eligibleParentIndices = new ArrayList<>();

    SelfReferenceHierarchyTracker(SelfRefHierarchyConfig config) {
        this.maxDepth = (config != null && config.getMaxDepth() != null)
                ? Math.max(1, config.getMaxDepth())
                : Integer.MAX_VALUE;
        this.rootRate = (config != null && config.getRootRate() != null)
                ? Math.clamp(config.getRootRate(), 0.0, 1.0)
                : 0.20;
    }

    /**
     * Picks the pool index of an existing eligible parent row (depth &lt; maxDepth), or {@code -1}
     * if this row should be a root node (depth 1).
     */
    int pickParentIndex(int rowIndex, boolean fkNullable, RandomGenerator rng) {
        if (eligibleParentIndices.isEmpty()) {
            return -1;
        }
        boolean makeRoot = rowIndex == 0 || (fkNullable && rng.nextDouble() < rootRate);
        if (makeRoot) {
            return -1;
        }
        return eligibleParentIndices.get(rng.nextInt(eligibleParentIndices.size()));
    }

    /**
     * Records the depth of the newly added row at {@code poolIndex} after its parent was assigned.
     */
    void recordNode(int poolIndex, int chosenParentPoolIndex) {
        int depth = (chosenParentPoolIndex < 0 || chosenParentPoolIndex >= depths.size())
                ? 1
                : depths.get(chosenParentPoolIndex) + 1;
        while (depths.size() <= poolIndex) {
            depths.add(1);
        }
        depths.set(poolIndex, depth);
        if (depth < maxDepth) {
            eligibleParentIndices.add(poolIndex);
        }
    }
}
