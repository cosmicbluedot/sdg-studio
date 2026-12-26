package dev.sdg.core.config;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.List;

/**
 * Opt-in deterministic outer-loop Chaos Engineering fault injection configuration.
 * Applied strictly outside {@code RowGenerationPipeline} via {@code ChaosInjectorRowSink}
 * so clean data generation and {@code QualityReport} invariants stay untainted when disabled.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ChaosConfig {

    public enum ChaosMode {
        NULL_NON_NULLABLE,
        NUMERIC_OUTLIER,
        STRING_TRUNCATE_OVERFLOW,
        BAD_DATE_FORMAT,
        DUPLICATE_ROW,
        FK_ORPHAN
    }

    private boolean enabled;
    private double rate = 0.01;
    private List<ChaosMode> modes = new ArrayList<>();
    private List<String> targetTables = new ArrayList<>();
    private boolean allowConstraintViolations;
    private Integer maxInjections;
    private Long seed;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public double getRate() {
        return rate;
    }

    public void setRate(double rate) {
        this.rate = rate;
    }

    public List<ChaosMode> getModes() {
        return modes == null ? List.of() : modes;
    }

    public void setModes(List<ChaosMode> modes) {
        this.modes = modes == null ? new ArrayList<>() : new ArrayList<>(modes);
    }

    public List<String> getTargetTables() {
        return targetTables == null ? List.of() : targetTables;
    }

    public void setTargetTables(List<String> targetTables) {
        this.targetTables = targetTables == null ? new ArrayList<>() : new ArrayList<>(targetTables);
    }

    public boolean isAllowConstraintViolations() {
        return allowConstraintViolations;
    }

    public void setAllowConstraintViolations(boolean allowConstraintViolations) {
        this.allowConstraintViolations = allowConstraintViolations;
    }

    public Integer getMaxInjections() {
        return maxInjections;
    }

    public void setMaxInjections(Integer maxInjections) {
        this.maxInjections = maxInjections;
    }

    public Long getSeed() {
        return seed;
    }

    public void setSeed(Long seed) {
        this.seed = seed;
    }
}
