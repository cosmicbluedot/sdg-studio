package dev.sdg.core.config;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Declarative ordered lifecycle / event-chain &amp; per-parent sibling-slot generator.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class LifecycleChainConfig {

    private String parentTable;
    private String sequenceColumn;
    private String dateColumn;
    private String anchorDateExpression;
    private Boolean businessDaysOnly;
    private List<LifecycleStepConfig> steps = new ArrayList<>();

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class LifecycleStepConfig {
        private String name;
        private String when;
        private Integer minCount = 1;
        private Integer maxCount = 1;
        private Double probability;
        private Integer dayGapMin = 0;
        private Integer dayGapMax = 30;
        private String dayGapDistribution; // UNIFORM (default), LOG_NORMAL, EXPONENTIAL, NORMAL
        private Double dayGapMedian;
        private Double dayGapP90;
        private Map<String, ColumnRuleConfig> columnOverrides = new LinkedHashMap<>();

        public LifecycleStepConfig() {}

        public static LifecycleStepConfig of(String name, int minCount, int maxCount) {
            LifecycleStepConfig step = new LifecycleStepConfig();
            step.setName(name);
            step.setMinCount(minCount);
            step.setMaxCount(maxCount);
            return step;
        }

        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public String getWhen() { return when; }
        public void setWhen(String when) { this.when = when; }
        public int getMinCount() { return minCount == null ? 1 : minCount; }
        public void setMinCount(Integer minCount) { this.minCount = minCount; }
        public int getMaxCount() { return maxCount == null ? 1 : maxCount; }
        public void setMaxCount(Integer maxCount) { this.maxCount = maxCount; }
        public Double getProbability() { return probability; }
        public void setProbability(Double probability) { this.probability = probability; }
        public int getDayGapMin() { return dayGapMin == null ? 0 : dayGapMin; }
        public void setDayGapMin(Integer dayGapMin) { this.dayGapMin = dayGapMin; }
        public int getDayGapMax() { return dayGapMax == null ? 30 : dayGapMax; }
        public void setDayGapMax(Integer dayGapMax) { this.dayGapMax = dayGapMax; }
        public String getDayGapDistribution() { return dayGapDistribution; }
        public void setDayGapDistribution(String dayGapDistribution) { this.dayGapDistribution = dayGapDistribution; }
        public Double getDayGapMedian() { return dayGapMedian; }
        public void setDayGapMedian(Double dayGapMedian) { this.dayGapMedian = dayGapMedian; }
        public Double getDayGapP90() { return dayGapP90; }
        public void setDayGapP90(Double dayGapP90) { this.dayGapP90 = dayGapP90; }
        public Map<String, ColumnRuleConfig> getColumnOverrides() {
            return columnOverrides == null ? Map.of() : columnOverrides;
        }
        public void setColumnOverrides(Map<String, ColumnRuleConfig> columnOverrides) {
            this.columnOverrides = columnOverrides == null ? new LinkedHashMap<>() : columnOverrides;
        }
    }

    public String getParentTable() { return parentTable; }
    public void setParentTable(String parentTable) { this.parentTable = parentTable; }
    public String getSequenceColumn() { return sequenceColumn; }
    public void setSequenceColumn(String sequenceColumn) { this.sequenceColumn = sequenceColumn; }
    public String getDateColumn() { return dateColumn; }
    public void setDateColumn(String dateColumn) { this.dateColumn = dateColumn; }
    public String getAnchorDateExpression() { return anchorDateExpression; }
    public void setAnchorDateExpression(String anchorDateExpression) { this.anchorDateExpression = anchorDateExpression; }
    public Boolean getBusinessDaysOnly() { return businessDaysOnly; }
    public void setBusinessDaysOnly(Boolean businessDaysOnly) { this.businessDaysOnly = businessDaysOnly; }
    public List<LifecycleStepConfig> getSteps() { return steps == null ? List.of() : steps; }
    public void setSteps(List<LifecycleStepConfig> steps) {
        this.steps = steps == null ? new ArrayList<>() : steps;
    }
}
