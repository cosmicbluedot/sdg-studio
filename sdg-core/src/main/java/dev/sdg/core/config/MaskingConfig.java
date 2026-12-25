package dev.sdg.core.config;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.sdg.core.generator.DataMasker;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reusable, Git-versionable Copy-and-Mask (PII Anonymization & Data Migration) policy stored under
 * {@code masking:} inside {@code sdg-project.yaml}.
 * <p>
 * Note: Database credentials are NEVER stored here — only non-secret migration policies, table
 * scope, FK handling mode, and per-table PII masking strategies.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class MaskingConfig {

    /**
     * Controls how foreign keys are handled when migrating data from Source to Target.
     */
    public enum FkHandlingMode {
        /** Topological parent-to-child order with automatic parent inclusion and FK-coherent child row filtering. */
        FK_COHERENT,
        /** Copy ONLY selected tables and temporarily suspend Target DB foreign key constraints during load. */
        DISABLE_TARGET_FKS,
        /** Copy ONLY selected tables without FK dependency checks or Target constraint modifications. */
        IGNORE_FKS
    }

    private FkHandlingMode fkMode = FkHandlingMode.FK_COHERENT;
    private boolean revalidateConstraints = false;
    private boolean preserveSourceIds = true;
    /** 0 means unlimited (migrate all rows via streaming); positive values cap rows per table. */
    private int defaultMaxRowsPerTable = 5_000;
    /** Optional per-commit JDBC batch size override (defaults to ProjectConfig.chunkCommitSize = 2000). */
    private Integer batchCommitSize;
    /** Number of concurrent worker threads migrating independent tables in parallel (1..8). */
    private int parallelism = 4;
    private Long seed;
    private List<String> includedTables = new ArrayList<>();
    private Map<String, String> tableWhereClauses = new LinkedHashMap<>();
    private Map<String, Integer> tableRowLimits = new LinkedHashMap<>();
    private Map<String, Map<String, DataMasker.MaskStrategy>> tables = new LinkedHashMap<>();
    private Map<String, Map<String, FpeColumnConfig>> fpeOptions = new LinkedHashMap<>();
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Map<String, Map<String, String>> exemptions = new LinkedHashMap<>();
    private SubsetConfig subset;

    public FkHandlingMode getFkMode() {
        return fkMode == null ? FkHandlingMode.FK_COHERENT : fkMode;
    }

    public void setFkMode(FkHandlingMode fkMode) {
        this.fkMode = fkMode;
    }

    public boolean isRevalidateConstraints() {
        return revalidateConstraints;
    }

    public void setRevalidateConstraints(boolean revalidateConstraints) {
        this.revalidateConstraints = revalidateConstraints;
    }

    public boolean isPreserveSourceIds() {
        return preserveSourceIds;
    }

    public void setPreserveSourceIds(boolean preserveSourceIds) {
        this.preserveSourceIds = preserveSourceIds;
    }

    public int getDefaultMaxRowsPerTable() {
        return Math.max(0, defaultMaxRowsPerTable);
    }

    public void setDefaultMaxRowsPerTable(int defaultMaxRowsPerTable) {
        this.defaultMaxRowsPerTable = Math.max(0, defaultMaxRowsPerTable);
    }

    public Integer getBatchCommitSize() {
        return batchCommitSize;
    }

    public void setBatchCommitSize(Integer batchCommitSize) {
        this.batchCommitSize = batchCommitSize;
    }

    public int getParallelism() {
        return Math.clamp(parallelism <= 0 ? 4 : parallelism, 1, 8);
    }

    public void setParallelism(int parallelism) {
        this.parallelism = Math.clamp(parallelism, 1, 8);
    }

    public Long getSeed() {
        return seed;
    }

    public void setSeed(Long seed) {
        this.seed = seed;
    }

    public List<String> getIncludedTables() {
        return includedTables;
    }

    public void setIncludedTables(List<String> includedTables) {
        this.includedTables = includedTables == null ? new ArrayList<>() : includedTables;
    }

    public Map<String, String> getTableWhereClauses() {
        return tableWhereClauses;
    }

    public void setTableWhereClauses(Map<String, String> tableWhereClauses) {
        this.tableWhereClauses = tableWhereClauses == null ? new LinkedHashMap<>() : tableWhereClauses;
    }

    public Map<String, Integer> getTableRowLimits() {
        return tableRowLimits;
    }

    public void setTableRowLimits(Map<String, Integer> tableRowLimits) {
        this.tableRowLimits = tableRowLimits == null ? new LinkedHashMap<>() : tableRowLimits;
    }

    public Map<String, Map<String, DataMasker.MaskStrategy>> getTables() {
        return tables;
    }

    public void setTables(Map<String, Map<String, DataMasker.MaskStrategy>> tables) {
        this.tables = tables == null ? new LinkedHashMap<>() : tables;
    }

    public Map<String, Map<String, FpeColumnConfig>> getFpeOptions() {
        return fpeOptions == null ? Map.of() : fpeOptions;
    }

    public void setFpeOptions(Map<String, Map<String, FpeColumnConfig>> fpeOptions) {
        this.fpeOptions = fpeOptions == null ? new LinkedHashMap<>() : fpeOptions;
    }

    public Map<String, Map<String, String>> getExemptions() {
        if (exemptions == null) {
            exemptions = new LinkedHashMap<>();
        }
        return exemptions;
    }

    public void setExemptions(Map<String, Map<String, String>> exemptions) {
        this.exemptions = exemptions == null ? new LinkedHashMap<>() : exemptions;
    }

    public SubsetConfig getSubset() {
        return subset;
    }

    public void setSubset(SubsetConfig subset) {
        this.subset = subset;
    }
}
