package dev.sdg.core.config;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Conditional probability table (CPT) rule linking 1+ conditioning columns (local or
 * {@code parent.<col>} / {@code fk.<fk>.<col>}) to weighted categorical outcomes on
 * {@link #targetColumn}. Keys in {@link #distributions} are pipe-joined strings
 * (e.g. {@code "US|ENTERPRISE"}), with {@code "*"} as an optional fallback.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class CategoricalDependencyConfig {

    private String name;
    private List<String> givenColumns = new ArrayList<>();
    private String targetColumn;
    private Map<String, List<ColumnRuleConfig.WeightedValue>> distributions = new LinkedHashMap<>();

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public List<String> getGivenColumns() { return givenColumns == null ? List.of() : givenColumns; }
    public void setGivenColumns(List<String> givenColumns) {
        this.givenColumns = givenColumns == null ? new ArrayList<>() : new ArrayList<>(givenColumns);
    }
    public String getTargetColumn() { return targetColumn; }
    public void setTargetColumn(String targetColumn) { this.targetColumn = targetColumn; }
    public Map<String, List<ColumnRuleConfig.WeightedValue>> getDistributions() {
        return distributions == null ? Map.of() : distributions;
    }
    public void setDistributions(Map<String, List<ColumnRuleConfig.WeightedValue>> distributions) {
        this.distributions = distributions == null ? new LinkedHashMap<>() : new LinkedHashMap<>(distributions);
    }
}
