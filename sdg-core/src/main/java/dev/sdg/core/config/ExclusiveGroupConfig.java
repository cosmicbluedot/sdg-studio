package dev.sdg.core.config;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.List;

/**
 * Mutually exclusive column group (XOR / exclusive-arc FKs).
 * <p>
 * Ensures that within each generated row, either exactly one ({@code required=true}) or at most one
 * ({@code required=false}) of the listed columns is populated while all sibling columns in the group
 * are forced to {@code NULL}. Works seamlessly for both regular columns and nullable arc foreign keys
 * (e.g. a payment referencing either {@code bank_account_id} OR {@code card_id}, never both).
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ExclusiveGroupConfig {

    private String name;
    private List<String> columns = new ArrayList<>();
    private Boolean required = Boolean.TRUE;
    private List<Integer> weights = new ArrayList<>();

    public ExclusiveGroupConfig() {}

    public static ExclusiveGroupConfig of(String name, List<String> columns, boolean required) {
        ExclusiveGroupConfig cfg = new ExclusiveGroupConfig();
        cfg.setName(name);
        cfg.setColumns(columns);
        cfg.setRequired(required);
        return cfg;
    }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public List<String> getColumns() { return columns == null ? List.of() : columns; }
    public void setColumns(List<String> columns) { this.columns = columns == null ? new ArrayList<>() : new ArrayList<>(columns); }
    public boolean isRequired() { return required == null || required; }
    public void setRequired(Boolean required) { this.required = required; }
    public List<Integer> getWeights() { return weights == null ? List.of() : weights; }
    public void setWeights(List<Integer> weights) { this.weights = weights == null ? new ArrayList<>() : new ArrayList<>(weights); }
}
