package dev.sdg.core.config;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Conditional parent-to-child cardinality rule.
 * <p>
 * Evaluated in declaration order per parent row using a sandboxed SpEL {@code when} predicate
 * against {@code #parent['col']}. The first matching rule determines how many child rows
 * ({@code minPerParent..maxPerParent}) that parent receives and optionally applies per-rule
 * {@code columnOverrides} to those child rows.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ParentCardinalityRuleConfig {

    private String name;
    private String when;
    private Integer minPerParent = 0;
    private Integer maxPerParent = 0;
    private String cardinalityDistribution; // UNIFORM (default), POISSON, NEGATIVE_BINOMIAL
    private Double cardinalityMean;
    private Double cardinalityDispersion;
    private Map<String, ColumnRuleConfig> columnOverrides = new LinkedHashMap<>();

    public ParentCardinalityRuleConfig() {}

    public static ParentCardinalityRuleConfig of(String name, String when, int minPerParent, int maxPerParent) {
        ParentCardinalityRuleConfig cfg = new ParentCardinalityRuleConfig();
        cfg.setName(name);
        cfg.setWhen(when);
        cfg.setMinPerParent(minPerParent);
        cfg.setMaxPerParent(maxPerParent);
        return cfg;
    }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getWhen() { return when; }
    public void setWhen(String when) { this.when = when; }
    public int getMinPerParent() { return minPerParent == null ? 0 : minPerParent; }
    public void setMinPerParent(Integer minPerParent) { this.minPerParent = minPerParent; }
    public int getMaxPerParent() { return maxPerParent == null ? 0 : maxPerParent; }
    public void setMaxPerParent(Integer maxPerParent) { this.maxPerParent = maxPerParent; }
    public String getCardinalityDistribution() { return cardinalityDistribution; }
    public void setCardinalityDistribution(String cardinalityDistribution) { this.cardinalityDistribution = cardinalityDistribution; }
    public Double getCardinalityMean() { return cardinalityMean; }
    public void setCardinalityMean(Double cardinalityMean) { this.cardinalityMean = cardinalityMean; }
    public Double getCardinalityDispersion() { return cardinalityDispersion; }
    public void setCardinalityDispersion(Double cardinalityDispersion) { this.cardinalityDispersion = cardinalityDispersion; }
    public Map<String, ColumnRuleConfig> getColumnOverrides() {
        return columnOverrides == null ? Map.of() : columnOverrides;
    }
    public void setColumnOverrides(Map<String, ColumnRuleConfig> columnOverrides) {
        this.columnOverrides = columnOverrides == null ? new LinkedHashMap<>() : columnOverrides;
    }
}
