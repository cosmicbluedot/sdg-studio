package dev.sdg.core.config;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Generation-time row-level business invariant predicate evaluated via sandboxed SpEL against
 * {@code #row}, {@code #parent}, and {@code #fk}.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class RowInvariantConfig {

    private String name;
    private String expression;
    private Integer maxRetries;

    public RowInvariantConfig() {}

    public static RowInvariantConfig of(String name, String expression) {
        RowInvariantConfig cfg = new RowInvariantConfig();
        cfg.setName(name);
        cfg.setExpression(expression);
        return cfg;
    }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getExpression() { return expression; }
    public void setExpression(String expression) { this.expression = expression; }
    public Integer getMaxRetries() { return maxRetries; }
    public void setMaxRetries(Integer maxRetries) { this.maxRetries = maxRetries; }
}
