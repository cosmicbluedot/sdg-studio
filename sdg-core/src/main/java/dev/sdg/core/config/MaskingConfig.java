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

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class WatermarkConfig {
        private String column;
        private String since;
        private String until;

        public String getColumn() { return column; }
        public void setColumn(String column) {
            this.column = (column == null || column.isBlank()) ? null : column.trim();
        }
        public String getSince() { return since; }
        public void setSince(String since) {
            this.since = (since == null || since.isBlank()) ? null : since.trim();
        }
        public String getUntil() { return until; }
        public void setUntil(String until) {
            this.until = (until == null || until.isBlank()) ? null : until.trim();
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class CopyMaskExecutionConfig {
        private String checkpointDir;
        private Integer checkpointIntervalRows = 50_000;
        private Integer queryTimeoutSeconds = 0;
        private Integer deleteChunkSize = 50_000;
        private String incrementalColumn;
        private String since;
        private String until;
        private Map<String, WatermarkConfig> tableWatermarks = new LinkedHashMap<>();
        private boolean resumeRecreateNoPk = false;
        private boolean upsertOnResume = true;

        public String getCheckpointDir() { return checkpointDir; }
        public void setCheckpointDir(String checkpointDir) {
            this.checkpointDir = (checkpointDir == null || checkpointDir.isBlank()) ? null : checkpointDir.trim();
        }
        public Integer getCheckpointIntervalRows() { return checkpointIntervalRows; }
        public int effectiveCheckpointIntervalRows() {
            return checkpointIntervalRows == null || checkpointIntervalRows <= 0 ? 50_000 : checkpointIntervalRows;
        }
        public void setCheckpointIntervalRows(Integer checkpointIntervalRows) { this.checkpointIntervalRows = checkpointIntervalRows; }
        public Integer getQueryTimeoutSeconds() { return queryTimeoutSeconds; }
        public int effectiveQueryTimeoutSeconds() {
            return queryTimeoutSeconds == null || queryTimeoutSeconds < 0 ? 0 : queryTimeoutSeconds;
        }
        public void setQueryTimeoutSeconds(Integer queryTimeoutSeconds) { this.queryTimeoutSeconds = queryTimeoutSeconds; }
        public Integer getDeleteChunkSize() { return deleteChunkSize; }
        public int effectiveDeleteChunkSize() {
            return deleteChunkSize == null || deleteChunkSize <= 0 ? 50_000 : deleteChunkSize;
        }
        public void setDeleteChunkSize(Integer deleteChunkSize) { this.deleteChunkSize = deleteChunkSize; }
        public String getIncrementalColumn() { return incrementalColumn; }
        public void setIncrementalColumn(String incrementalColumn) {
            this.incrementalColumn = (incrementalColumn == null || incrementalColumn.isBlank()) ? null : incrementalColumn.trim();
        }
        public String getSince() { return since; }
        public void setSince(String since) {
            this.since = (since == null || since.isBlank()) ? null : since.trim();
        }
        public String getUntil() { return until; }
        public void setUntil(String until) {
            this.until = (until == null || until.isBlank()) ? null : until.trim();
        }
        public Map<String, WatermarkConfig> getTableWatermarks() {
            return tableWatermarks == null ? Map.of() : tableWatermarks;
        }
        public void setTableWatermarks(Map<String, WatermarkConfig> tableWatermarks) {
            this.tableWatermarks = tableWatermarks == null ? new LinkedHashMap<>() : tableWatermarks;
        }
        public boolean isResumeRecreateNoPk() { return resumeRecreateNoPk; }
        public void setResumeRecreateNoPk(boolean resumeRecreateNoPk) { this.resumeRecreateNoPk = resumeRecreateNoPk; }
        public boolean isUpsertOnResume() { return upsertOnResume; }
        public void setUpsertOnResume(boolean upsertOnResume) { this.upsertOnResume = upsertOnResume; }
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
    private CopyMaskExecutionConfig execution;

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

    public CopyMaskExecutionConfig getExecution() {
        return execution;
    }

    public void setExecution(CopyMaskExecutionConfig execution) {
        this.execution = execution;
    }
}
