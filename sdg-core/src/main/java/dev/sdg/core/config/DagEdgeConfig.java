package dev.sdg.core.config;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Constructive acyclic directed-graph (DAG) edge constraint for bridge/edge tables
 * ({@code sourceColumn -> targetColumn}), enforcing topological ordering ({@code u_ordinal < v_ordinal}),
 * optional edge deduplication, and bounded in/out-degrees in {@code COMPONENT} / unsharded runs.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class DagEdgeConfig {

    private String name;
    private String sourceColumn;
    private String targetColumn;
    private Boolean enforceAcyclic = Boolean.TRUE;
    private Boolean allowDuplicateEdges = Boolean.FALSE;
    private Integer maxInDegree;
    private Integer maxOutDegree;

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getSourceColumn() { return sourceColumn; }
    public void setSourceColumn(String sourceColumn) { this.sourceColumn = sourceColumn; }

    public String getTargetColumn() { return targetColumn; }
    public void setTargetColumn(String targetColumn) { this.targetColumn = targetColumn; }

    public Boolean getEnforceAcyclic() { return enforceAcyclic; }
    public boolean isEnforceAcyclic() { return enforceAcyclic == null || Boolean.TRUE.equals(enforceAcyclic); }
    public void setEnforceAcyclic(Boolean enforceAcyclic) { this.enforceAcyclic = enforceAcyclic; }

    public Boolean getAllowDuplicateEdges() { return allowDuplicateEdges; }
    public boolean isAllowDuplicateEdges() { return Boolean.TRUE.equals(allowDuplicateEdges); }
    public void setAllowDuplicateEdges(Boolean allowDuplicateEdges) { this.allowDuplicateEdges = allowDuplicateEdges; }

    public Integer getMaxInDegree() { return maxInDegree; }
    public void setMaxInDegree(Integer maxInDegree) { this.maxInDegree = maxInDegree; }

    public Integer getMaxOutDegree() { return maxOutDegree; }
    public void setMaxOutDegree(Integer maxOutDegree) { this.maxOutDegree = maxOutDegree; }
}
