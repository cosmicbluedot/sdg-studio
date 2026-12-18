package dev.sdg.core.config;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Sequential AR(1) / Random-Walk time-series drift rule per entity partition (e.g. per
 * {@code account_id} or driving parent PK). Keeps consecutive generated rows realistic
 * for balances, MRR, prices, and sensor telemetry where {@code y[t]} evolves smoothly
 * from {@code y[t-1]}.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class TimeSeriesDriftConfig {

    private String name;
    /** Numeric target column (e.g. {@code balance}, {@code mrr}, {@code temperature}). */
    private String column;
    /** Optional local partition column or {@code parent.<col>}; defaults to driving parent PK. */
    private String partitionBy;
    /** AR(1) persistence {@code phi} in {@code [-0.99, 1.0]} ({@code 1.0} = pure random walk). */
    private Double autocorrelation = 0.85;
    /** Additive drift added each step (e.g. {@code 25.0} or {@code -5.0}). */
    private Double driftPerStep = 0.0;
    /** Multiplicative drift per step (e.g. {@code 0.02} for +2% per step). */
    private Double driftPctPerStep = 0.0;
    /** Innovation noise standard deviation per step (defaults to ~10% of column span). */
    private Double shockStdDev;
    /** Optional lower bound (falls back to column rule &amp; CHECK min). */
    private Double min;
    /** Optional upper bound (falls back to column rule &amp; CHECK max). */
    private Double max;
    /** Optional fixed starting value for the first row of each entity. */
    private Double initialValue;
    /** Optional SpEL expression for starting value (e.g. {@code #parent['opening_balance']}). */
    private String initialExpression;

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getColumn() { return column; }
    public void setColumn(String column) { this.column = column; }
    public String getPartitionBy() { return partitionBy; }
    public void setPartitionBy(String partitionBy) { this.partitionBy = partitionBy; }
    public double getAutocorrelation() { return autocorrelation == null ? 0.85 : autocorrelation; }
    public void setAutocorrelation(Double autocorrelation) { this.autocorrelation = autocorrelation; }
    public double getDriftPerStep() { return driftPerStep == null ? 0.0 : driftPerStep; }
    public void setDriftPerStep(Double driftPerStep) { this.driftPerStep = driftPerStep; }
    public double getDriftPctPerStep() { return driftPctPerStep == null ? 0.0 : driftPctPerStep; }
    public void setDriftPctPerStep(Double driftPctPerStep) { this.driftPctPerStep = driftPctPerStep; }
    public Double getShockStdDev() { return shockStdDev; }
    public void setShockStdDev(Double shockStdDev) { this.shockStdDev = shockStdDev; }
    public Double getMin() { return min; }
    public void setMin(Double min) { this.min = min; }
    public Double getMax() { return max; }
    public void setMax(Double max) { this.max = max; }
    public Double getInitialValue() { return initialValue; }
    public void setInitialValue(Double initialValue) { this.initialValue = initialValue; }
    public String getInitialExpression() { return initialExpression; }
    public void setInitialExpression(String initialExpression) { this.initialExpression = initialExpression; }
}
