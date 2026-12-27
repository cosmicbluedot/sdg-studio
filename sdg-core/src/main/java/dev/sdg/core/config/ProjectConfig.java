package dev.sdg.core.config;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import dev.sdg.core.api.PublicApi;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.schema.TableId;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Root workspace configuration serialized to/from {@code sdg-project.yaml} and shared across
 * Web UI, CLI, and CI/CD pipelines.
 */
@PublicApi
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ProjectConfig {

    /** Current {@code sdg-project.yaml} schema version emitted by this SDG Studio release. */
    public static final String CURRENT_SCHEMA_VERSION = "0.8";
    /** Implicit schema version assumed for legacy YAML files that omit {@code schemaVersion}. */
    public static final String LEGACY_DEFAULT_SCHEMA_VERSION = "0.5";

    private String schemaVersion;
    private String name = "default-project";
    private DialectId dialect = DialectId.GENERIC;
    private String locale = "en-US";
    private String referenceDate;
    private long seed = 42L;
    private int defaultRows = 100;
    private double edgeCaseRate = 0.0;
    private int chunkCommitSize = 2000;
    private Integer workers;
    private ShardConfig sharding;
    private List<String> ddlFiles = new ArrayList<>();
    private List<DataSourceConfig> dataSources = new ArrayList<>();
    private List<String> projectTables = new ArrayList<>();
    private List<String> subsetTables = new ArrayList<>();
    private boolean includeChildTables = false;
    private List<String> protectedHostPatterns = new ArrayList<>(List.of("(?i).*prod.*", "(?i).*prd.*"));
    private Map<String, ColumnRuleConfig> templates = new LinkedHashMap<>();
    private Map<String, String> templateColumnPatterns = new LinkedHashMap<>();
    private List<LogicalForeignKeyConfig> logicalForeignKeys = new ArrayList<>();
    private List<AssertionConfig> assertions = new ArrayList<>();
    private List<BusinessInvariantConfig> invariants = new ArrayList<>();
    private List<TargetProjectionConfig> targetProjections = new ArrayList<>();
    private MaskingConfig masking;
    private HolidayCalendarConfig holidayCalendar;
    private ChaosConfig chaos;
    private Map<String, TableConfig> tables = new LinkedHashMap<>();

    @JsonIgnore
    private transient TableKeyIndex tableKeyIndex;

    private record IndexedKey(int order, String rawKey) {}

    private static final class TableKeyIndex {
        final Map<String, TableConfig> sourceMap;
        final int size;
        final Map<String, IndexedKey> byFullCanonical;
        final Map<String, IndexedKey> byDsAndBare;
        final Map<String, IndexedKey> bySqlOnly;
        final Map<String, IndexedKey> byBareOnly;
        final Map<String, IndexedKey> byRawUpper;

        TableKeyIndex(Map<String, TableConfig> sourceMap) {
            this.sourceMap = sourceMap;
            this.size = sourceMap.size();
            int cap = Math.max(16, size * 2);
            this.byFullCanonical = new HashMap<>(cap);
            this.byDsAndBare = new HashMap<>();
            this.bySqlOnly = new HashMap<>(cap);
            this.byBareOnly = new HashMap<>(cap);
            this.byRawUpper = new HashMap<>(cap);

            int pos = 0;
            for (String rawKey : sourceMap.keySet()) {
                if (rawKey == null) {
                    pos++;
                    continue;
                }
                IndexedKey entry = new IndexedKey(pos++, rawKey);
                byRawUpper.putIfAbsent(rawKey.toUpperCase(Locale.ROOT), entry);

                String trimmed = rawKey.trim();
                String ds = null;
                int sep = trimmed.indexOf("::");
                if (sep > 0 && sep < trimmed.length() - 2) {
                    ds = trimmed.substring(0, sep).trim();
                    trimmed = trimmed.substring(sep + 2).trim();
                }
                int dot = trimmed.indexOf('.');
                boolean hasSchema = dot > 0 && dot < trimmed.length() - 1;
                TableId parsed = TableId.parse(rawKey, null, null);
                if (ds != null && hasSchema) {
                    byFullCanonical.putIfAbsent(parsed.canonicalKey(), entry);
                } else if (ds != null) {
                    String dsBare = (parsed.dataSource() + "::" + parsed.name()).toUpperCase(Locale.ROOT);
                    byDsAndBare.putIfAbsent(dsBare, entry);
                } else if (hasSchema) {
                    bySqlOnly.putIfAbsent(parsed.sqlName().toUpperCase(Locale.ROOT), entry);
                } else {
                    byBareOnly.putIfAbsent(parsed.name().toUpperCase(Locale.ROOT), entry);
                }
            }
        }

        String resolveRawKey(TableId tableId) {
            IndexedKey best = null;
            if (tableId.dataSource() != null && tableId.schema() != null) {
                best = earlier(best, byFullCanonical.get(tableId.canonicalKey()));
            }
            if (tableId.dataSource() != null) {
                String dsBare = (tableId.dataSource() + "::" + tableId.name()).toUpperCase(Locale.ROOT);
                best = earlier(best, byDsAndBare.get(dsBare));
            }
            if (tableId.schema() != null) {
                best = earlier(best, bySqlOnly.get(tableId.sqlName().toUpperCase(Locale.ROOT)));
            }
            best = earlier(best, byBareOnly.get(tableId.name().toUpperCase(Locale.ROOT)));
            if (best != null) {
                return best.rawKey();
            }

            IndexedKey fb = earlier(
                    byRawUpper.get(tableId.sqlName().toUpperCase(Locale.ROOT)),
                    byRawUpper.get(tableId.name().toUpperCase(Locale.ROOT))
            );
            return fb != null ? fb.rawKey() : null;
        }

        private static IndexedKey earlier(IndexedKey a, IndexedKey b) {
            if (a == null) return b;
            if (b == null) return a;
            return a.order() <= b.order() ? a : b;
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class AssertionConfig {
        private String name;
        private String table;
        private String column;
        private Long minRows;
        private Long maxRows;
        private Double maxNullRate;
        private Long minDistinct;
        private Double maxSlicedWasserstein;

        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public String getTable() { return table; }
        public void setTable(String table) { this.table = table; }
        public String getColumn() { return column; }
        public void setColumn(String column) { this.column = column; }
        public Long getMinRows() { return minRows; }
        public void setMinRows(Long minRows) { this.minRows = minRows; }
        public Long getMaxRows() { return maxRows; }
        public void setMaxRows(Long maxRows) { this.maxRows = maxRows; }
        public Double getMaxNullRate() { return maxNullRate; }
        public void setMaxNullRate(Double maxNullRate) { this.maxNullRate = maxNullRate; }
        public Long getMinDistinct() { return minDistinct; }
        public void setMinDistinct(Long minDistinct) { this.minDistinct = minDistinct; }
        public Double getMaxSlicedWasserstein() { return maxSlicedWasserstein; }
        public void setMaxSlicedWasserstein(Double maxSlicedWasserstein) { this.maxSlicedWasserstein = maxSlicedWasserstein; }
    }

    public static class LogicalForeignKeyConfig {
        private String name;
        private String sourceTable;
        private List<String> sourceColumns = new ArrayList<>();
        private String targetTable;
        private List<String> targetColumns = new ArrayList<>();

        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public String getSourceTable() { return sourceTable; }
        public void setSourceTable(String sourceTable) { this.sourceTable = sourceTable; }
        public List<String> getSourceColumns() { return sourceColumns; }
        public void setSourceColumns(List<String> sourceColumns) { this.sourceColumns = sourceColumns; }
        public String getTargetTable() { return targetTable; }
        public void setTargetTable(String targetTable) { this.targetTable = targetTable; }
        public List<String> getTargetColumns() { return targetColumns; }
        public void setTargetColumns(List<String> targetColumns) { this.targetColumns = targetColumns; }
    }

    public Optional<TableConfig> findTableConfig(TableId tableId) {
        if (tables == null || tableId == null || tables.isEmpty()) return Optional.empty();
        TableKeyIndex idx = getOrBuildTableKeyIndex();
        String rawKey = idx.resolveRawKey(tableId);
        if (rawKey != null) {
            if (tables.containsKey(rawKey)) {
                return Optional.ofNullable(tables.get(rawKey));
            }
            // Key was replaced in-place at identical map size; rebuild once and retry
            idx = rebuildTableKeyIndex();
            rawKey = idx.resolveRawKey(tableId);
            return rawKey != null ? Optional.ofNullable(tables.get(rawKey)) : Optional.empty();
        }
        // Fast guard for same-size key swap where new key matches directly
        if (tables.containsKey(tableId.qualifiedName())
                || tables.containsKey(tableId.sqlName())
                || tables.containsKey(tableId.name())) {
            idx = rebuildTableKeyIndex();
            rawKey = idx.resolveRawKey(tableId);
            return rawKey != null ? Optional.ofNullable(tables.get(rawKey)) : Optional.empty();
        }
        return Optional.empty();
    }

    private TableKeyIndex getOrBuildTableKeyIndex() {
        TableKeyIndex idx = this.tableKeyIndex;
        if (idx != null && idx.sourceMap == this.tables && idx.size == this.tables.size()) {
            return idx;
        }
        return rebuildTableKeyIndex();
    }

    private TableKeyIndex rebuildTableKeyIndex() {
        TableKeyIndex built = new TableKeyIndex(this.tables);
        this.tableKeyIndex = built;
        return built;
    }

    public boolean isMultiDataSource() {
        return dataSources != null && dataSources.size() > 1;
    }

    public Optional<DataSourceConfig> findDataSource(String id) {
        if (dataSources == null || id == null) return Optional.empty();
        return dataSources.stream().filter(ds -> id.equalsIgnoreCase(ds.getId())).findFirst();
    }

    /**
     * Resolves a column's effective rule by combining explicit column config, referenced template,
     * and wildcard column-name template patterns (e.g. {@code *_MEMBER_ID -> nine_digit_id}).
     */
    public Optional<ColumnRuleConfig> resolveColumnRule(TableId tableId, String columnName) {
        ColumnRuleConfig explicit = findTableConfig(tableId)
                .map(tc -> findColumnCaseInsensitive(tc.getColumns(), columnName))
                .orElse(null);

        if (explicit != null) {
            if (explicit.getTemplate() != null && templates != null) {
                ColumnRuleConfig base = templates.get(explicit.getTemplate());
                return Optional.of(explicit.mergeOver(base));
            }
            return Optional.of(explicit);
        }

        if (templateColumnPatterns != null && templates != null) {
            for (Map.Entry<String, String> entry : templateColumnPatterns.entrySet()) {
                if (wildcardMatches(entry.getKey(), columnName)) {
                    ColumnRuleConfig tpl = templates.get(entry.getValue());
                    if (tpl != null) return Optional.of(tpl);
                }
            }
        }
        return Optional.empty();
    }

    private static ColumnRuleConfig findColumnCaseInsensitive(Map<String, ColumnRuleConfig> cols, String name) {
        if (cols == null || cols.isEmpty() || name == null) return null;
        ColumnRuleConfig exact = cols.get(name);
        if (exact != null) return exact;
        for (Map.Entry<String, ColumnRuleConfig> e : cols.entrySet()) {
            if (e.getKey().equalsIgnoreCase(name)) return e.getValue();
        }
        return null;
    }

    private static boolean wildcardMatches(String pattern, String value) {
        if (pattern == null || value == null) return false;
        int p = 0, v = 0, starIdx = -1, matchIdx = 0;
        int pLen = pattern.length(), vLen = value.length();
        while (v < vLen) {
            if (p < pLen && (pattern.charAt(p) == '?'
                    || Character.toLowerCase(pattern.charAt(p)) == Character.toLowerCase(value.charAt(v)))) {
                p++;
                v++;
            } else if (p < pLen && pattern.charAt(p) == '*') {
                starIdx = p++;
                matchIdx = v;
            } else if (starIdx != -1) {
                p = starIdx + 1;
                v = ++matchIdx;
            } else {
                return false;
            }
        }
        while (p < pLen && pattern.charAt(p) == '*') {
            p++;
        }
        return p == pLen;
    }

    public String getSchemaVersion() { return schemaVersion; }
    public void setSchemaVersion(String schemaVersion) {
        this.schemaVersion = (schemaVersion == null || schemaVersion.isBlank()) ? null : schemaVersion.trim();
    }

    @JsonIgnore
    public String effectiveSchemaVersion() {
        return schemaVersion == null || schemaVersion.isBlank() ? LEGACY_DEFAULT_SCHEMA_VERSION : schemaVersion.trim();
    }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    @JsonProperty("dialect")
    public DialectId getDialectId() { return dialect == null ? DialectId.GENERIC : dialect; }
    @JsonProperty("dialect")
    public void setDialectId(DialectId dialectId) { this.dialect = dialectId == null ? DialectId.GENERIC : dialectId; }
    @JsonIgnore
    public DialectType getDialect() { return getDialectId().toLegacyTypeOrGeneric(); }
    @JsonIgnore
    public void setDialect(DialectType dialect) { this.dialect = DialectId.from(dialect); }
    public String getLocale() { return locale == null || locale.isBlank() ? "en-US" : locale; }
    public void setLocale(String locale) { this.locale = locale; }
    public String getReferenceDate() { return referenceDate; }
    public void setReferenceDate(String referenceDate) { this.referenceDate = referenceDate; }
    public long getSeed() { return seed; }
    public void setSeed(long seed) { this.seed = seed; }
    public int getDefaultRows() { return defaultRows; }
    public void setDefaultRows(int defaultRows) { this.defaultRows = defaultRows; }
    public double getEdgeCaseRate() { return edgeCaseRate; }
    public void setEdgeCaseRate(double edgeCaseRate) { this.edgeCaseRate = edgeCaseRate; }
    public int getChunkCommitSize() { return chunkCommitSize; }
    public void setChunkCommitSize(int chunkCommitSize) { this.chunkCommitSize = chunkCommitSize; }
    public Integer getWorkers() { return workers; }
    public void setWorkers(Integer workers) { this.workers = workers; }
    public ShardConfig getSharding() { return sharding; }
    public void setSharding(ShardConfig sharding) { this.sharding = sharding; }
    public List<String> getDdlFiles() { return ddlFiles; }
    public void setDdlFiles(List<String> ddlFiles) { this.ddlFiles = ddlFiles; }
    public List<DataSourceConfig> getDataSources() { return dataSources; }
    public void setDataSources(List<DataSourceConfig> dataSources) { this.dataSources = dataSources; }
    public List<String> getProjectTables() { return projectTables; }
    public void setProjectTables(List<String> projectTables) { this.projectTables = projectTables == null ? new ArrayList<>() : projectTables; }
    public List<String> getSubsetTables() { return subsetTables; }
    public void setSubsetTables(List<String> subsetTables) { this.subsetTables = subsetTables; }
    public boolean isIncludeChildTables() { return includeChildTables; }
    public void setIncludeChildTables(boolean includeChildTables) { this.includeChildTables = includeChildTables; }
    public List<String> getProtectedHostPatterns() { return protectedHostPatterns; }
    public void setProtectedHostPatterns(List<String> protectedHostPatterns) { this.protectedHostPatterns = protectedHostPatterns; }
    public Map<String, ColumnRuleConfig> getTemplates() { return templates; }
    public void setTemplates(Map<String, ColumnRuleConfig> templates) { this.templates = templates; }
    public Map<String, String> getTemplateColumnPatterns() { return templateColumnPatterns; }
    public void setTemplateColumnPatterns(Map<String, String> templateColumnPatterns) { this.templateColumnPatterns = templateColumnPatterns; }
    public List<LogicalForeignKeyConfig> getLogicalForeignKeys() { return logicalForeignKeys; }
    public void setLogicalForeignKeys(List<LogicalForeignKeyConfig> logicalForeignKeys) { this.logicalForeignKeys = logicalForeignKeys; }
    public List<AssertionConfig> getAssertions() { return assertions == null ? List.of() : assertions; }
    public void setAssertions(List<AssertionConfig> assertions) {
        this.assertions = assertions == null ? new ArrayList<>() : assertions;
    }
    public List<BusinessInvariantConfig> getInvariants() { return invariants == null ? List.of() : invariants; }
    public void setInvariants(List<BusinessInvariantConfig> invariants) {
        this.invariants = invariants == null ? new ArrayList<>() : invariants;
    }
    public List<TargetProjectionConfig> getTargetProjections() {
        return targetProjections == null ? List.of() : targetProjections;
    }
    public void setTargetProjections(List<TargetProjectionConfig> targetProjections) {
        this.targetProjections = targetProjections == null ? new ArrayList<>() : targetProjections;
    }
    public MaskingConfig getMasking() { return masking; }
    public void setMasking(MaskingConfig masking) { this.masking = masking; }
    public HolidayCalendarConfig getHolidayCalendar() { return holidayCalendar; }
    public void setHolidayCalendar(HolidayCalendarConfig holidayCalendar) { this.holidayCalendar = holidayCalendar; }
    public ChaosConfig getChaos() { return chaos; }
    public void setChaos(ChaosConfig chaos) { this.chaos = chaos; }
    public Map<String, TableConfig> getTables() { return tables; }
    public void setTables(Map<String, TableConfig> tables) {
        this.tables = tables;
        this.tableKeyIndex = null;
    }
}
