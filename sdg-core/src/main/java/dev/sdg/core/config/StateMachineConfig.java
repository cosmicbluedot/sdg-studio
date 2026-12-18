package dev.sdg.core.config;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Weighted branching Finite State Machine (Markov workflow lifecycle) per parent entity.
 * <p>
 * Supports conditional guard routing ({@code #parent} / {@code #step}), weighted branching,
 * bounded retry/appeal loops ({@code maxVisitsPerState} + {@code maxTransitions}), terminal states,
 * and strictly monotonic event dates with optional business-day snapping.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class StateMachineConfig {

    private String name;
    private String parentTable;
    private String stateColumn;
    private String sequenceColumn;
    private String dateColumn;
    private String anchorDateExpression;
    private Boolean businessDaysOnly;
    private String initialState;
    private Integer maxTransitions;
    private Integer maxVisitsPerState;
    private List<StateConfig> states = new ArrayList<>();

    public StateMachineConfig() {}

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getParentTable() { return parentTable; }
    public void setParentTable(String parentTable) { this.parentTable = parentTable; }

    public String getStateColumn() { return stateColumn; }
    public void setStateColumn(String stateColumn) { this.stateColumn = stateColumn; }

    public String getSequenceColumn() { return sequenceColumn; }
    public void setSequenceColumn(String sequenceColumn) { this.sequenceColumn = sequenceColumn; }

    public String getDateColumn() { return dateColumn; }
    public void setDateColumn(String dateColumn) { this.dateColumn = dateColumn; }

    public String getAnchorDateExpression() { return anchorDateExpression; }
    public void setAnchorDateExpression(String anchorDateExpression) { this.anchorDateExpression = anchorDateExpression; }

    public Boolean getBusinessDaysOnly() { return businessDaysOnly; }
    public void setBusinessDaysOnly(Boolean businessDaysOnly) { this.businessDaysOnly = businessDaysOnly; }

    public String getInitialState() { return initialState; }
    public void setInitialState(String initialState) { this.initialState = initialState; }

    public Integer getMaxTransitions() { return maxTransitions == null ? 12 : Math.max(1, maxTransitions); }
    public void setMaxTransitions(Integer maxTransitions) { this.maxTransitions = maxTransitions; }

    public Integer getMaxVisitsPerState() { return maxVisitsPerState == null ? 2 : Math.max(1, maxVisitsPerState); }
    public void setMaxVisitsPerState(Integer maxVisitsPerState) { this.maxVisitsPerState = maxVisitsPerState; }

    public List<StateConfig> getStates() { return states == null ? List.of() : states; }
    public void setStates(List<StateConfig> states) {
        this.states = states == null ? new ArrayList<>() : new ArrayList<>(states);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class StateConfig {
        private String name;
        private Boolean terminal;
        private Integer dayGapMin;
        private Integer dayGapMax;
        private String dayGapDistribution; // UNIFORM (default), LOG_NORMAL, EXPONENTIAL, NORMAL
        private Double dayGapMedian;
        private Double dayGapP90;
        private Map<String, ColumnRuleConfig> columnOverrides = new LinkedHashMap<>();
        private List<TransitionConfig> transitions = new ArrayList<>();

        public StateConfig() {}

        public static StateConfig of(String name, boolean terminal, int dayGapMin, int dayGapMax, List<TransitionConfig> transitions) {
            StateConfig s = new StateConfig();
            s.name = name;
            s.terminal = terminal;
            s.dayGapMin = dayGapMin;
            s.dayGapMax = dayGapMax;
            s.transitions = transitions == null ? new ArrayList<>() : new ArrayList<>(transitions);
            return s;
        }

        public String getName() { return name; }
        public void setName(String name) { this.name = name; }

        public Boolean getTerminal() { return terminal; }
        public boolean isTerminal() { return Boolean.TRUE.equals(terminal); }
        public void setTerminal(Boolean terminal) { this.terminal = terminal; }

        public int getDayGapMin() { return dayGapMin == null ? 0 : Math.max(0, dayGapMin); }
        public void setDayGapMin(Integer dayGapMin) { this.dayGapMin = dayGapMin; }

        public int getDayGapMax() { return dayGapMax == null ? Math.max(getDayGapMin(), 7) : Math.max(getDayGapMin(), dayGapMax); }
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
            this.columnOverrides = columnOverrides == null ? new LinkedHashMap<>() : new LinkedHashMap<>(columnOverrides);
        }

        public List<TransitionConfig> getTransitions() { return transitions == null ? List.of() : transitions; }
        public void setTransitions(List<TransitionConfig> transitions) {
            this.transitions = transitions == null ? new ArrayList<>() : new ArrayList<>(transitions);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class TransitionConfig {
        private String to;
        private Integer weight;
        private String when;

        public TransitionConfig() {}

        public static TransitionConfig of(String to, int weight) {
            return of(to, weight, null);
        }

        public static TransitionConfig of(String to, int weight, String when) {
            TransitionConfig t = new TransitionConfig();
            t.to = to;
            t.weight = weight;
            t.when = when;
            return t;
        }

        public String getTo() { return to; }
        public void setTo(String to) { this.to = to; }

        public int getWeight() { return weight == null ? 1 : Math.max(1, weight); }
        public void setWeight(Integer weight) { this.weight = weight; }

        public String getWhen() { return when; }
        public void setWhen(String when) { this.when = when; }
    }
}
