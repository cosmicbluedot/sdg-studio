package dev.sdg.core.config;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.List;

/**
 * Declarative time-series seasonality, growth trend, and anomaly-burst curve for
 * {@code DATE}, {@code TIMESTAMP}, and {@code LEGACY_DATE} columns when
 * {@code distribution = "SEASONAL"}.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class SeasonalPatternConfig {

    /**
     * Optional named preset merged under explicit weight overrides:
     * {@code CUSTOM}, {@code BUSINESS_HOURS}, {@code MONTH_END_SURGE},
     * {@code Q4_RETAIL}, {@code WEEKEND_HEAVY}, {@code GROWTH_TREND}.
     */
    private String preset;
    /** 7 non-negative weights ordered Monday (index 0) through Sunday (index 6). */
    private List<Double> dayOfWeekWeights;
    /** 24 non-negative weights ordered hour 0 through hour 23 (applied to TIMESTAMP columns). */
    private List<Double> hourOfDayWeights;
    /** 12 non-negative weights ordered January (index 0) through December (index 11). */
    private List<Double> monthOfYearWeights;
    /** Multiplicative annual growth rate (e.g. {@code 0.25} for +25%/yr, {@code -0.10} for -10%/yr). */
    private Double trendPerYear;
    /** Optional multiplier applied to the last 7 days of each month (e.g. {@code 2.5}). */
    private Double monthEndBoost;
    /** Optional surge or dip windows (e.g. Black Friday or maintenance outage). */
    private List<AnomalyWindow> anomalyWindows = new ArrayList<>();

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class AnomalyWindow {
        private String label;
        private String startDate;
        private String endDate;
        private Double multiplier = 3.0;

        public AnomalyWindow() {}

        public AnomalyWindow(String label, String startDate, String endDate, double multiplier) {
            this.label = label;
            this.startDate = startDate;
            this.endDate = endDate;
            this.multiplier = multiplier;
        }

        public String getLabel() { return label; }
        public void setLabel(String label) { this.label = label; }
        public String getStartDate() { return startDate; }
        public void setStartDate(String startDate) { this.startDate = startDate; }
        public String getEndDate() { return endDate; }
        public void setEndDate(String endDate) { this.endDate = endDate; }
        public Double getMultiplier() { return multiplier == null ? Double.valueOf(1.0) : multiplier; }
        public void setMultiplier(Double multiplier) { this.multiplier = multiplier; }
    }

    public String getPreset() { return preset; }
    public void setPreset(String preset) { this.preset = preset; }
    public List<Double> getDayOfWeekWeights() { return dayOfWeekWeights; }
    public void setDayOfWeekWeights(List<Double> dayOfWeekWeights) { this.dayOfWeekWeights = dayOfWeekWeights; }
    public List<Double> getHourOfDayWeights() { return hourOfDayWeights; }
    public void setHourOfDayWeights(List<Double> hourOfDayWeights) { this.hourOfDayWeights = hourOfDayWeights; }
    public List<Double> getMonthOfYearWeights() { return monthOfYearWeights; }
    public void setMonthOfYearWeights(List<Double> monthOfYearWeights) { this.monthOfYearWeights = monthOfYearWeights; }
    public Double getTrendPerYear() { return trendPerYear; }
    public void setTrendPerYear(Double trendPerYear) { this.trendPerYear = trendPerYear; }
    public Double getMonthEndBoost() { return monthEndBoost; }
    public void setMonthEndBoost(Double monthEndBoost) { this.monthEndBoost = monthEndBoost; }
    public List<AnomalyWindow> getAnomalyWindows() { return anomalyWindows == null ? List.of() : anomalyWindows; }
    public void setAnomalyWindows(List<AnomalyWindow> anomalyWindows) {
        this.anomalyWindows = anomalyWindows == null ? new ArrayList<>() : new ArrayList<>(anomalyWindows);
    }
}
