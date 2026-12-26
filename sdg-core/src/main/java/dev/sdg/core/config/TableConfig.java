package dev.sdg.core.config;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Per-table generation configuration: mode, row count or parent cardinality, scenarios,
 * correlated column groups, filtered/polymorphic FKs, and per-column rules.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class TableConfig {

    private TableMode mode = TableMode.GENERATE;
    private Integer rows;
    private String parentTable;
    private Integer minPerParent;
    private Integer maxPerParent;
    private String cardinalityDistribution; // UNIFORM (default), POISSON, NEGATIVE_BINOMIAL
    private Double cardinalityMean;
    private Double cardinalityDispersion;
    private String fkDistribution = "UNIFORM"; // UNIFORM or ZIPF (80/20 Pareto skew)
    private String seedFile;
    private List<CorrelatedGroupConfig> correlatedGroups = new ArrayList<>();
    private List<ScenarioConfig> scenarios = new ArrayList<>();
    private List<FilteredForeignKeyConfig> filteredForeignKeys = new ArrayList<>();
    private List<PolymorphicForeignKeyConfig> polymorphicForeignKeys = new ArrayList<>();
    private List<RollupRuleConfig> rollups = new ArrayList<>();
    private List<LookupGroupConfig> lookupGroups = new ArrayList<>();
    private Scd2Config scd2;
    private List<ParentCardinalityRuleConfig> parentCardinalityRules = new ArrayList<>();
    private LifecycleChainConfig lifecycleChain;
    private List<SiblingSplitConfig> siblingSplits = new ArrayList<>();
    private List<ExclusiveGroupConfig> exclusiveGroups = new ArrayList<>();
    private List<LogicalUniqueKeyConfig> logicalUniqueKeys = new ArrayList<>();
    private List<RowInvariantConfig> rowInvariants = new ArrayList<>();
    private SelfRefHierarchyConfig selfRefHierarchy;
    private List<ScopedForeignKeyConfig> scopedForeignKeys = new ArrayList<>();
    private StateMachineConfig stateMachine;
    private List<NonOverlappingRangeConfig> nonOverlappingRanges = new ArrayList<>();
    private List<LinkedColumnsConfig> linkedColumns = new ArrayList<>();
    private List<NullGroupConfig> nullGroups = new ArrayList<>();
    private List<TimeSeriesDriftConfig> timeSeriesDrifts = new ArrayList<>();
    private List<CategoricalDependencyConfig> categoricalDependencies = new ArrayList<>();
    private List<LedgerAccumulatorConfig> stateAccumulators = new ArrayList<>();
    private List<DagEdgeConfig> dagEdges = new ArrayList<>();
    private Map<String, ColumnRuleConfig> columns = new LinkedHashMap<>();

    /**
     * Correlated custom lookup CSV group: picks one row from a CSV file (optionally weighted)
     * and populates multiple related table columns together as a consistent tuple.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class LookupGroupConfig {
        private String csvFile;
        private Map<String, String> columnMapping = new LinkedHashMap<>(); // tableCol -> csvHeader
        private String weightColumn;

        public String getCsvFile() { return csvFile; }
        public void setCsvFile(String csvFile) { this.csvFile = csvFile; }
        public Map<String, String> getColumnMapping() { return columnMapping; }
        public void setColumnMapping(Map<String, String> columnMapping) { this.columnMapping = columnMapping; }
        public String getWeightColumn() { return weightColumn; }
        public void setWeightColumn(String weightColumn) { this.weightColumn = weightColumn; }
    }

    /**
     * Slowly Changing Dimension (SCD Type 2) effective-dated history chain generator:
     * groups rows into multi-version entities with contiguous, non-overlapping effective/expiration
     * dates, open-ended current version ({@code 9999-12-31}), and optional current flag.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Scd2Config {
        private String entityKeyColumn;
        private String effectiveDateColumn;
        private String expirationDateColumn;
        private String currentFlagColumn;
        private String currentFlagTrue = "Y";
        private String currentFlagFalse = "N";
        private String openEndDate = "9999-12-31";
        private int minVersions = 2;
        private int maxVersions = 4;
        private String startDate = "TODAY-2y";

        public String getEntityKeyColumn() { return entityKeyColumn; }
        public void setEntityKeyColumn(String entityKeyColumn) { this.entityKeyColumn = entityKeyColumn; }
        public String getEffectiveDateColumn() { return effectiveDateColumn; }
        public void setEffectiveDateColumn(String effectiveDateColumn) { this.effectiveDateColumn = effectiveDateColumn; }
        public String getExpirationDateColumn() { return expirationDateColumn; }
        public void setExpirationDateColumn(String expirationDateColumn) { this.expirationDateColumn = expirationDateColumn; }
        public String getCurrentFlagColumn() { return currentFlagColumn; }
        public void setCurrentFlagColumn(String currentFlagColumn) { this.currentFlagColumn = currentFlagColumn; }
        public String getCurrentFlagTrue() { return currentFlagTrue == null ? "Y" : currentFlagTrue; }
        public void setCurrentFlagTrue(String currentFlagTrue) { this.currentFlagTrue = currentFlagTrue; }
        public String getCurrentFlagFalse() { return currentFlagFalse == null ? "N" : currentFlagFalse; }
        public void setCurrentFlagFalse(String currentFlagFalse) { this.currentFlagFalse = currentFlagFalse; }
        public String getOpenEndDate() { return openEndDate == null || openEndDate.isBlank() ? "9999-12-31" : openEndDate; }
        public void setOpenEndDate(String openEndDate) { this.openEndDate = openEndDate; }
        public int getMinVersions() { return Math.max(1, minVersions); }
        public void setMinVersions(int minVersions) { this.minVersions = minVersions; }
        public int getMaxVersions() { return Math.max(getMinVersions(), maxVersions); }
        public void setMaxVersions(int maxVersions) { this.maxVersions = maxVersions; }
        public String getStartDate() { return startDate == null || startDate.isBlank() ? "TODAY-2y" : startDate; }
        public void setStartDate(String startDate) { this.startDate = startDate; }
    }

    /**
     * Cross-table post-child parent aggregate rollup (e.g. {@code sales_orders.total_amount = SUM(order_lines.line_total)}).
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class RollupRuleConfig {
        private String targetColumn;
        private String childTable;
        private String childColumn;
        private String function = "SUM"; // SUM, COUNT, MIN, MAX, AVG, FIRST, LAST
        private String where;            // optional SpEL filter on child #row
        private String orderByColumn;    // optional ordering column for FIRST / LAST
        private List<String> childFkColumns = new ArrayList<>();

        public RollupRuleConfig() {}

        public RollupRuleConfig(String targetColumn, String childTable, String childColumn, String function) {
            this.targetColumn = targetColumn;
            this.childTable = childTable;
            this.childColumn = childColumn;
            this.function = function;
        }

        public String getTargetColumn() { return targetColumn; }
        public void setTargetColumn(String targetColumn) { this.targetColumn = targetColumn; }
        public String getChildTable() { return childTable; }
        public void setChildTable(String childTable) { this.childTable = childTable; }
        public String getChildColumn() { return childColumn; }
        public void setChildColumn(String childColumn) { this.childColumn = childColumn; }
        public String getFunction() { return function == null || function.isBlank() ? "SUM" : function; }
        public void setFunction(String function) { this.function = function; }
        public String getWhere() { return where; }
        public void setWhere(String where) { this.where = where; }
        public String getOrderByColumn() { return orderByColumn; }
        public void setOrderByColumn(String orderByColumn) { this.orderByColumn = orderByColumn; }
        public List<String> getChildFkColumns() { return childFkColumns == null ? List.of() : childFkColumns; }
        public void setChildFkColumns(List<String> childFkColumns) {
            this.childFkColumns = childFkColumns == null ? new ArrayList<>() : childFkColumns;
        }
    }

    public static class CorrelatedGroupConfig {
        private String type; // US_ADDRESS, PERSON_EMAIL
        private Map<String, String> columns = new LinkedHashMap<>();

        public String getType() { return type; }
        public void setType(String type) { this.type = type; }
        public Map<String, String> getColumns() { return columns; }
        public void setColumns(Map<String, String> columns) { this.columns = columns; }
    }

    public static class ScenarioConfig {
        private String name;
        private int count;
        private Map<String, ColumnRuleConfig> columnOverrides = new LinkedHashMap<>();

        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public int getCount() { return count; }
        public void setCount(int count) { this.count = count; }
        public Map<String, ColumnRuleConfig> getColumnOverrides() { return columnOverrides; }
        public void setColumnOverrides(Map<String, ColumnRuleConfig> columnOverrides) { this.columnOverrides = columnOverrides; }
    }

    public static class FilteredForeignKeyConfig {
        private List<String> fkColumns = new ArrayList<>();
        private String parentFilterColumn;
        private List<String> parentAllowedValues = new ArrayList<>();

        public List<String> getFkColumns() { return fkColumns; }
        public void setFkColumns(List<String> fkColumns) { this.fkColumns = fkColumns; }
        public String getParentFilterColumn() { return parentFilterColumn; }
        public void setParentFilterColumn(String parentFilterColumn) { this.parentFilterColumn = parentFilterColumn; }
        public List<String> getParentAllowedValues() { return parentAllowedValues; }
        public void setParentAllowedValues(List<String> parentAllowedValues) { this.parentAllowedValues = parentAllowedValues; }
    }

    public static class PolymorphicTarget {
        private String table;
        private String column;

        public PolymorphicTarget() {}
        public PolymorphicTarget(String table, String column) {
            this.table = table;
            this.column = column;
        }

        public String getTable() { return table; }
        public void setTable(String table) { this.table = table; }
        public String getColumn() { return column; }
        public void setColumn(String column) { this.column = column; }
    }

    public static class PolymorphicForeignKeyConfig {
        private String discriminatorColumn;
        private String targetColumn;
        private String matchColumn;
        private String localColumn;
        private Map<String, Integer> weights = new LinkedHashMap<>();
        private Map<String, PolymorphicTarget> targets = new LinkedHashMap<>();

        public String getDiscriminatorColumn() { return discriminatorColumn; }
        public void setDiscriminatorColumn(String discriminatorColumn) { this.discriminatorColumn = discriminatorColumn; }
        public String getTargetColumn() { return targetColumn; }
        public void setTargetColumn(String targetColumn) { this.targetColumn = targetColumn; }
        public String getMatchColumn() { return matchColumn; }
        public void setMatchColumn(String matchColumn) { this.matchColumn = matchColumn; }
        public String getLocalColumn() { return localColumn; }
        public void setLocalColumn(String localColumn) { this.localColumn = localColumn; }
        public Map<String, Integer> getWeights() { return weights == null ? Map.of() : weights; }
        public void setWeights(Map<String, Integer> weights) {
            this.weights = weights == null ? new LinkedHashMap<>() : new LinkedHashMap<>(weights);
        }
        public Map<String, PolymorphicTarget> getTargets() { return targets; }
        public void setTargets(Map<String, PolymorphicTarget> targets) { this.targets = targets; }
    }

    public TableMode getMode() { return mode == null ? TableMode.GENERATE : mode; }
    public void setMode(TableMode mode) { this.mode = mode; }
    public Integer getRows() { return rows; }
    public void setRows(Integer rows) { this.rows = rows; }
    public String getParentTable() { return parentTable; }
    public void setParentTable(String parentTable) { this.parentTable = parentTable; }
    public Integer getMinPerParent() { return minPerParent; }
    public void setMinPerParent(Integer minPerParent) { this.minPerParent = minPerParent; }
    public Integer getMaxPerParent() { return maxPerParent; }
    public void setMaxPerParent(Integer maxPerParent) { this.maxPerParent = maxPerParent; }
    public String getCardinalityDistribution() { return cardinalityDistribution; }
    public void setCardinalityDistribution(String cardinalityDistribution) { this.cardinalityDistribution = cardinalityDistribution; }
    public Double getCardinalityMean() { return cardinalityMean; }
    public void setCardinalityMean(Double cardinalityMean) { this.cardinalityMean = cardinalityMean; }
    public Double getCardinalityDispersion() { return cardinalityDispersion; }
    public void setCardinalityDispersion(Double cardinalityDispersion) { this.cardinalityDispersion = cardinalityDispersion; }
    public String getFkDistribution() { return fkDistribution == null || fkDistribution.isBlank() ? "UNIFORM" : fkDistribution; }
    public void setFkDistribution(String fkDistribution) { this.fkDistribution = fkDistribution; }
    public String getSeedFile() { return seedFile; }
    public void setSeedFile(String seedFile) { this.seedFile = seedFile; }
    public List<CorrelatedGroupConfig> getCorrelatedGroups() { return correlatedGroups; }
    public void setCorrelatedGroups(List<CorrelatedGroupConfig> correlatedGroups) { this.correlatedGroups = correlatedGroups; }
    public List<ScenarioConfig> getScenarios() { return scenarios; }
    public void setScenarios(List<ScenarioConfig> scenarios) { this.scenarios = scenarios; }
    public List<FilteredForeignKeyConfig> getFilteredForeignKeys() { return filteredForeignKeys; }
    public void setFilteredForeignKeys(List<FilteredForeignKeyConfig> filteredForeignKeys) { this.filteredForeignKeys = filteredForeignKeys; }
    public List<PolymorphicForeignKeyConfig> getPolymorphicForeignKeys() { return polymorphicForeignKeys; }
    public void setPolymorphicForeignKeys(List<PolymorphicForeignKeyConfig> polymorphicForeignKeys) { this.polymorphicForeignKeys = polymorphicForeignKeys; }
    public List<RollupRuleConfig> getRollups() { return rollups; }
    public void setRollups(List<RollupRuleConfig> rollups) { this.rollups = rollups; }
    public List<LookupGroupConfig> getLookupGroups() { return lookupGroups == null ? List.of() : lookupGroups; }
    public void setLookupGroups(List<LookupGroupConfig> lookupGroups) {
        this.lookupGroups = lookupGroups == null ? new ArrayList<>() : lookupGroups;
    }
    public Scd2Config getScd2() { return scd2; }
    public void setScd2(Scd2Config scd2) { this.scd2 = scd2; }
    public List<ParentCardinalityRuleConfig> getParentCardinalityRules() {
        return parentCardinalityRules == null ? List.of() : parentCardinalityRules;
    }
    public void setParentCardinalityRules(List<ParentCardinalityRuleConfig> parentCardinalityRules) {
        this.parentCardinalityRules = parentCardinalityRules == null ? new ArrayList<>() : parentCardinalityRules;
    }
    public LifecycleChainConfig getLifecycleChain() { return lifecycleChain; }
    public void setLifecycleChain(LifecycleChainConfig lifecycleChain) { this.lifecycleChain = lifecycleChain; }
    public List<SiblingSplitConfig> getSiblingSplits() {
        return siblingSplits == null ? List.of() : siblingSplits;
    }
    public void setSiblingSplits(List<SiblingSplitConfig> siblingSplits) {
        this.siblingSplits = siblingSplits == null ? new ArrayList<>() : siblingSplits;
    }
    public List<ExclusiveGroupConfig> getExclusiveGroups() {
        return exclusiveGroups == null ? List.of() : exclusiveGroups;
    }
    public void setExclusiveGroups(List<ExclusiveGroupConfig> exclusiveGroups) {
        this.exclusiveGroups = exclusiveGroups == null ? new ArrayList<>() : exclusiveGroups;
    }
    public List<LogicalUniqueKeyConfig> getLogicalUniqueKeys() {
        return logicalUniqueKeys == null ? List.of() : logicalUniqueKeys;
    }
    public void setLogicalUniqueKeys(List<LogicalUniqueKeyConfig> logicalUniqueKeys) {
        this.logicalUniqueKeys = logicalUniqueKeys == null ? new ArrayList<>() : logicalUniqueKeys;
    }
    public List<RowInvariantConfig> getRowInvariants() {
        return rowInvariants == null ? List.of() : rowInvariants;
    }
    public void setRowInvariants(List<RowInvariantConfig> rowInvariants) {
        this.rowInvariants = rowInvariants == null ? new ArrayList<>() : rowInvariants;
    }
    public SelfRefHierarchyConfig getSelfRefHierarchy() { return selfRefHierarchy; }
    public void setSelfRefHierarchy(SelfRefHierarchyConfig selfRefHierarchy) { this.selfRefHierarchy = selfRefHierarchy; }
    public List<ScopedForeignKeyConfig> getScopedForeignKeys() {
        return scopedForeignKeys == null ? List.of() : scopedForeignKeys;
    }
    public void setScopedForeignKeys(List<ScopedForeignKeyConfig> scopedForeignKeys) {
        this.scopedForeignKeys = scopedForeignKeys == null ? new ArrayList<>() : new ArrayList<>(scopedForeignKeys);
    }
    public StateMachineConfig getStateMachine() { return stateMachine; }
    public void setStateMachine(StateMachineConfig stateMachine) { this.stateMachine = stateMachine; }
    public List<NonOverlappingRangeConfig> getNonOverlappingRanges() {
        return nonOverlappingRanges == null ? List.of() : nonOverlappingRanges;
    }
    public void setNonOverlappingRanges(List<NonOverlappingRangeConfig> nonOverlappingRanges) {
        this.nonOverlappingRanges = nonOverlappingRanges == null ? new ArrayList<>() : new ArrayList<>(nonOverlappingRanges);
    }
    public List<LinkedColumnsConfig> getLinkedColumns() {
        return linkedColumns == null ? List.of() : linkedColumns;
    }
    public void setLinkedColumns(List<LinkedColumnsConfig> linkedColumns) {
        this.linkedColumns = linkedColumns == null ? new ArrayList<>() : new ArrayList<>(linkedColumns);
    }
    public List<NullGroupConfig> getNullGroups() {
        return nullGroups == null ? List.of() : nullGroups;
    }
    public void setNullGroups(List<NullGroupConfig> nullGroups) {
        this.nullGroups = nullGroups == null ? new ArrayList<>() : new ArrayList<>(nullGroups);
    }
    public List<TimeSeriesDriftConfig> getTimeSeriesDrifts() {
        return timeSeriesDrifts == null ? List.of() : timeSeriesDrifts;
    }
    public void setTimeSeriesDrifts(List<TimeSeriesDriftConfig> timeSeriesDrifts) {
        this.timeSeriesDrifts = timeSeriesDrifts == null ? new ArrayList<>() : new ArrayList<>(timeSeriesDrifts);
    }
    public List<CategoricalDependencyConfig> getCategoricalDependencies() {
        return categoricalDependencies == null ? List.of() : categoricalDependencies;
    }
    public void setCategoricalDependencies(List<CategoricalDependencyConfig> categoricalDependencies) {
        this.categoricalDependencies = categoricalDependencies == null ? new ArrayList<>() : new ArrayList<>(categoricalDependencies);
    }
    public List<LedgerAccumulatorConfig> getStateAccumulators() {
        return stateAccumulators == null ? List.of() : stateAccumulators;
    }
    public void setStateAccumulators(List<LedgerAccumulatorConfig> stateAccumulators) {
        this.stateAccumulators = stateAccumulators == null ? new ArrayList<>() : new ArrayList<>(stateAccumulators);
    }
    public List<DagEdgeConfig> getDagEdges() {
        return dagEdges == null ? List.of() : dagEdges;
    }
    public void setDagEdges(List<DagEdgeConfig> dagEdges) {
        this.dagEdges = dagEdges == null ? new ArrayList<>() : new ArrayList<>(dagEdges);
    }
    public Map<String, ColumnRuleConfig> getColumns() { return columns; }
    public void setColumns(Map<String, ColumnRuleConfig> columns) { this.columns = columns; }
}
