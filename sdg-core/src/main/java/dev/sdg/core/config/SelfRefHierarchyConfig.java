package dev.sdg.core.config;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Controls tree depth and root probability for self-referencing foreign keys (e.g. {@code manager_id},
 * {@code parent_category_id}, {@code parent_account_id}), guaranteeing acyclic trees whose depth
 * never exceeds {@code maxDepth}.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class SelfRefHierarchyConfig {

    private Integer maxDepth = 5;
    private Double rootRate = 0.10;

    public SelfRefHierarchyConfig() {}

    public static SelfRefHierarchyConfig of(int maxDepth, double rootRate) {
        SelfRefHierarchyConfig cfg = new SelfRefHierarchyConfig();
        cfg.setMaxDepth(maxDepth);
        cfg.setRootRate(rootRate);
        return cfg;
    }

    public Integer getMaxDepth() { return maxDepth; }
    public void setMaxDepth(Integer maxDepth) { this.maxDepth = maxDepth; }
    public Double getRootRate() { return rootRate; }
    public void setRootRate(Double rootRate) { this.rootRate = rootRate; }
}
