package dev.sdg.core.config;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.List;

/**
 * Correlated nullability ("Blank Together") rule ensuring a group of 2+ nullable columns
 * are either all {@code NULL} together or all populated together — either at a fixed
 * {@link #nullRate} or conditioned on a row/parent SpEL expression {@link #when}
 * (e.g. {@code shipped_at}, {@code carrier}, {@code tracking_number} all NULL when
 * {@code status == 'PENDING'}).
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class NullGroupConfig {

    private String name;
    private List<String> columns = new ArrayList<>();
    /** Probability all columns are NULL together (when {@code when} is blank or evaluates true). */
    private Double nullRate;
    /** Optional SpEL guard (e.g. {@code #row['status'] == 'PENDING'}). */
    private String when;
    /** When {@code when} is set and evaluates false, force all columns non-null (default {@code true}). */
    private Boolean inverseWhenFalse;

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public List<String> getColumns() { return columns == null ? List.of() : columns; }
    public void setColumns(List<String> columns) {
        this.columns = columns == null ? new ArrayList<>() : new ArrayList<>(columns);
    }
    public Double getNullRate() { return nullRate; }
    public void setNullRate(Double nullRate) { this.nullRate = nullRate; }
    public String getWhen() { return when; }
    public void setWhen(String when) { this.when = when; }
    public Boolean getInverseWhenFalse() { return inverseWhenFalse; }
    public boolean isInverseWhenFalse() { return inverseWhenFalse == null || Boolean.TRUE.equals(inverseWhenFalse); }
    public void setInverseWhenFalse(Boolean inverseWhenFalse) { this.inverseWhenFalse = inverseWhenFalse; }
}
