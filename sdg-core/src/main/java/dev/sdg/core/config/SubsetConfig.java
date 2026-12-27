package dev.sdg.core.config;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.List;

/**
 * Declarative anchor-driven Smart Relational Subsetting configuration stored under
 * {@code masking.subset} inside {@code sdg-project.yaml}.
 * <p>
 * Drives the two-phase referentially-intact subsetting algorithm:
 * <ol>
 *   <li>Select seed rows from {@link #anchorTable} (by percentage, row count, or {@code WHERE} filter).</li>
 *   <li><b>Downward closure</b> (optional): walk outgoing child FKs from the anchor to capture related descendants.</li>
 *   <li><b>Upward fixpoint closure</b> (default {@code true}): walk outgoing parent FKs (and self-referencing
 *       ancestors) from every selected row until fixpoint — without reversing back down into unrelated sibling rows.</li>
 *   <li><b>Full-copy reference tables</b>: include lookup tables in full (plus their upward parents).</li>
 * </ol>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class SubsetConfig {

    public enum SampleMode {
        /** Deterministically sample {@code percent}% of anchor rows matching optional {@code whereClause}. */
        PERCENT,
        /** Deterministically sample up to {@code rowCount} anchor rows matching optional {@code whereClause}. */
        ROW_COUNT,
        /** Select all anchor rows matching {@code whereClause} (capped by {@code maxAnchorRows}). */
        WHERE_ONLY
    }

    public enum SubsetExecutionMode {
        /** Use DB session temp-table semi-joins when writable, falling back to out-of-core on read-only standbys or DDL errors. */
        AUTO,
        /** Force DB session temp-table semi-join resolution. */
        TEMP_TABLE,
        /** Force keyset-cursor + Roaring64Bitmap / spillable out-of-core resolution (safe for read-only replicas). */
        OUT_OF_CORE
    }

    private boolean enabled = false;
    private String anchorTable;
    private SampleMode mode = SampleMode.PERCENT;
    private Double percent = 10.0;
    private Integer rowCount = 500;
    private String whereClause;
    private Integer maxAnchorRows = 50_000;
    private boolean includeDownward = true;
    private boolean includeUpward = true;
    private boolean includeSelfRefAncestors = true;
    private Integer maxDownwardDepth;
    private Integer maxChildrenPerParent;
    /** Safety cap per non-anchor table during resolution ({@code 0} = unlimited). */
    private Integer maxRowsPerTable = 100_000;
    private List<String> fullCopyTables = new ArrayList<>();
    private List<String> excludedTables = new ArrayList<>();
    private Long seed;
    private SubsetExecutionMode executionMode = SubsetExecutionMode.AUTO;
    private Integer spillThresholdKeys = 250_000;
    private Boolean useCatalogRowEstimates = Boolean.TRUE;

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public String getAnchorTable() { return anchorTable; }
    public void setAnchorTable(String anchorTable) {
        this.anchorTable = (anchorTable == null || anchorTable.isBlank()) ? null : anchorTable.trim();
    }
    public SampleMode getMode() { return mode == null ? SampleMode.PERCENT : mode; }
    public void setMode(SampleMode mode) { this.mode = mode; }
    public Double getPercent() { return percent; }
    public double effectivePercent() {
        double p = percent == null || !Double.isFinite(percent) ? 10.0 : percent;
        return Math.clamp(p, 0.01, 100.0);
    }
    public void setPercent(Double percent) { this.percent = percent; }
    public Integer getRowCount() { return rowCount; }
    public int effectiveRowCount() { return rowCount == null || rowCount <= 0 ? 500 : rowCount; }
    public void setRowCount(Integer rowCount) { this.rowCount = rowCount; }
    public String getWhereClause() { return whereClause; }
    public void setWhereClause(String whereClause) {
        this.whereClause = (whereClause == null || whereClause.isBlank()) ? null : whereClause.trim();
    }
    public Integer getMaxAnchorRows() { return maxAnchorRows; }
    public int effectiveMaxAnchorRows() { return maxAnchorRows == null ? 50_000 : Math.max(0, maxAnchorRows); }
    public void setMaxAnchorRows(Integer maxAnchorRows) { this.maxAnchorRows = maxAnchorRows; }
    public boolean isIncludeDownward() { return includeDownward; }
    public void setIncludeDownward(boolean includeDownward) { this.includeDownward = includeDownward; }
    public boolean isIncludeUpward() { return includeUpward; }
    public void setIncludeUpward(boolean includeUpward) { this.includeUpward = includeUpward; }
    public boolean isIncludeSelfRefAncestors() { return includeSelfRefAncestors; }
    public void setIncludeSelfRefAncestors(boolean includeSelfRefAncestors) { this.includeSelfRefAncestors = includeSelfRefAncestors; }
    public Integer getMaxDownwardDepth() { return maxDownwardDepth; }
    public void setMaxDownwardDepth(Integer maxDownwardDepth) {
        this.maxDownwardDepth = (maxDownwardDepth == null || maxDownwardDepth < 0) ? null : maxDownwardDepth;
    }
    public Integer getMaxChildrenPerParent() { return maxChildrenPerParent; }
    public void setMaxChildrenPerParent(Integer maxChildrenPerParent) {
        this.maxChildrenPerParent = (maxChildrenPerParent == null || maxChildrenPerParent <= 0) ? null : maxChildrenPerParent;
    }
    public Integer getMaxRowsPerTable() { return maxRowsPerTable; }
    public int effectiveMaxRowsPerTable() { return maxRowsPerTable == null ? 100_000 : Math.max(0, maxRowsPerTable); }
    public void setMaxRowsPerTable(Integer maxRowsPerTable) { this.maxRowsPerTable = maxRowsPerTable; }
    public List<String> getFullCopyTables() { return fullCopyTables == null ? List.of() : fullCopyTables; }
    public void setFullCopyTables(List<String> fullCopyTables) {
        this.fullCopyTables = fullCopyTables == null ? new ArrayList<>() : new ArrayList<>(fullCopyTables);
    }
    public List<String> getExcludedTables() { return excludedTables == null ? List.of() : excludedTables; }
    public void setExcludedTables(List<String> excludedTables) {
        this.excludedTables = excludedTables == null ? new ArrayList<>() : new ArrayList<>(excludedTables);
    }
    public Long getSeed() { return seed; }
    public void setSeed(Long seed) { this.seed = seed; }
    public SubsetExecutionMode getExecutionMode() { return executionMode == null ? SubsetExecutionMode.AUTO : executionMode; }
    public void setExecutionMode(SubsetExecutionMode executionMode) { this.executionMode = executionMode; }
    public Integer getSpillThresholdKeys() { return spillThresholdKeys; }
    public int effectiveSpillThresholdKeys() { return spillThresholdKeys == null || spillThresholdKeys <= 0 ? 250_000 : spillThresholdKeys; }
    public void setSpillThresholdKeys(Integer spillThresholdKeys) { this.spillThresholdKeys = spillThresholdKeys; }
    public Boolean getUseCatalogRowEstimates() { return useCatalogRowEstimates; }
    public boolean isUseCatalogRowEstimates() { return useCatalogRowEstimates == null || useCatalogRowEstimates; }
    public void setUseCatalogRowEstimates(Boolean useCatalogRowEstimates) { this.useCatalogRowEstimates = useCatalogRowEstimates; }
}
