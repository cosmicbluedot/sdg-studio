package dev.sdg.core.config;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Declarative rule for a single column (or a reusable named template).
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ColumnRuleConfig {

    private String template;
    private GeneratorType type;
    private Double nullRate;
    private Boolean unique;
    private Double edgeCaseRate;

    // PATTERN / REGEX
    private String mask;
    private String regex;

    // SEQUENCE
    private Long start;
    private Long step;
    private String format;

    // STRING
    private Integer minLength;
    private Integer maxLength;
    private String charset; // ALPHA, ALPHANUMERIC, ALPHANUMERIC_UPPER, NUMERIC, UPPERCASE, LOWERCASE

    // CODE_SET
    private List<WeightedValue> values;

    // RANGE (numeric & date) + realistic distributions
    private BigDecimal min;
    private BigDecimal max;
    private Integer scale;
    private String distribution; // UNIFORM (default), NORMAL, LOG_NORMAL, EMPIRICAL, POISSON, NEGATIVE_BINOMIAL, BETA, PARETO, EXPONENTIAL, RECENT_WEIGHTED, SEASONAL
    private BigDecimal mean;
    private BigDecimal stdDev;
    private BigDecimal median;
    private BigDecimal p10;
    private BigDecimal p90;
    private Double alpha;      // Beta / Pareto shape alpha > 0
    private Double beta;       // Beta shape beta > 0
    private Double dispersion; // Negative Binomial size parameter r > 0 (smaller = spikier)
    private Double zeroRate;
    private List<QuantilePoint> quantiles;
    private WhatIfOverlay whatIf;
    private SeasonalPatternConfig seasonalPattern;
    private String startDate;
    private String endDate;
    private Boolean businessDaysOnly;

    // RELATIVE_DATE
    private String afterColumn;
    private Integer minDays;
    private Integer maxDays;

    // LEGACY_DATE
    private Boolean asNumber;

    // PAYLOAD (JSON / XML)
    private String payloadFormat;
    private String payloadTemplate;

    // FAKER
    private String provider;

    // COMPUTED / CONDITIONAL / WEIGHTED_MIX
    private String expression;
    private String when;
    private ColumnRuleConfig thenRule;
    private List<ConditionalBranch> cases;
    private ColumnRuleConfig elseRule;
    private List<WeightedVariant> variants;

    // TIERED_BRACKET
    private String inputColumn;
    private List<BracketTier> brackets;

    // CUSTOM (PluginRegistry CustomRuleProvider)
    private String customRuleType;
    private Map<String, Object> customRuleParams;

    // CONSTANT
    private Object constantValue;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class BracketTier {
        private BigDecimal upTo;
        private BigDecimal rate;
        private BigDecimal flatFee;

        public BracketTier() {}

        public static BracketTier of(BigDecimal upTo, BigDecimal rate, BigDecimal flatFee) {
            BracketTier t = new BracketTier();
            t.upTo = upTo;
            t.rate = rate;
            t.flatFee = flatFee;
            return t;
        }

        public BigDecimal getUpTo() { return upTo; }
        public void setUpTo(BigDecimal upTo) { this.upTo = upTo; }
        public BigDecimal getRate() { return rate; }
        public void setRate(BigDecimal rate) { this.rate = rate; }
        public BigDecimal getFlatFee() { return flatFee; }
        public void setFlatFee(BigDecimal flatFee) { this.flatFee = flatFee; }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class ConditionalBranch {
        private String when;
        private ColumnRuleConfig thenRule;

        public ConditionalBranch() {}

        public static ConditionalBranch of(String when, ColumnRuleConfig thenRule) {
            ConditionalBranch b = new ConditionalBranch();
            b.when = when;
            b.thenRule = thenRule;
            return b;
        }

        public String getWhen() { return when; }
        public void setWhen(String when) { this.when = when; }
        public ColumnRuleConfig getThenRule() { return thenRule; }
        public void setThenRule(ColumnRuleConfig thenRule) { this.thenRule = thenRule; }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class WeightedVariant {
        private String label;
        private Integer weight;
        private ColumnRuleConfig rule;

        public WeightedVariant() {}

        public static WeightedVariant of(String label, int weight, ColumnRuleConfig rule) {
            WeightedVariant v = new WeightedVariant();
            v.label = label;
            v.weight = weight;
            v.rule = rule;
            return v;
        }

        public String getLabel() { return label; }
        public void setLabel(String label) { this.label = label; }
        public int getWeight() { return weight != null && weight > 0 ? weight : 1; }
        public void setWeight(Integer weight) { this.weight = weight; }
        public ColumnRuleConfig getRule() { return rule; }
        public void setRule(ColumnRuleConfig rule) { this.rule = rule; }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class WhatIfOverlay {
        private Boolean enabled = true;
        private Double shiftPct = 0.0;
        private Double spreadMultiplier = 1.0;
        private Double outlierRate = 0.0;
        private Double outlierMinMultiplier = 4.0;
        private Double outlierMaxMultiplier = 10.0;

        public Boolean getEnabled() { return enabled; }
        public boolean isEnabled() { return enabled == null || Boolean.TRUE.equals(enabled); }
        public void setEnabled(Boolean enabled) { this.enabled = enabled; }
        public Double getShiftPct() { return shiftPct; }
        public void setShiftPct(Double shiftPct) { this.shiftPct = shiftPct; }
        public Double getSpreadMultiplier() { return spreadMultiplier; }
        public void setSpreadMultiplier(Double spreadMultiplier) { this.spreadMultiplier = spreadMultiplier; }
        public Double getOutlierRate() { return outlierRate; }
        public void setOutlierRate(Double outlierRate) { this.outlierRate = outlierRate; }
        public Double getOutlierMinMultiplier() { return outlierMinMultiplier; }
        public void setOutlierMinMultiplier(Double outlierMinMultiplier) { this.outlierMinMultiplier = outlierMinMultiplier; }
        public Double getOutlierMaxMultiplier() { return outlierMaxMultiplier; }
        public void setOutlierMaxMultiplier(Double outlierMaxMultiplier) { this.outlierMaxMultiplier = outlierMaxMultiplier; }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class QuantilePoint {
        private double p;
        private double value;

        public QuantilePoint() {}

        public QuantilePoint(double p, double value) {
            this.p = p;
            this.value = value;
        }

        public double getP() { return p; }
        public void setP(double p) { this.p = p; }
        public double getValue() { return value; }
        public void setValue(double value) { this.value = value; }
    }

    public static class WeightedValue {
        private String value;
        private int weight = 1;

        public WeightedValue() {}

        public WeightedValue(String value, int weight) {
            this.value = value;
            this.weight = weight;
        }

        public String getValue() { return value; }
        public void setValue(String value) { this.value = value; }
        public int getWeight() { return weight; }
        public void setWeight(int weight) { this.weight = weight; }
    }

    /**
     * Merges a base template with column-level overrides (non-null override fields win).
     */
    public ColumnRuleConfig mergeOver(ColumnRuleConfig base) {
        if (base == null) return this;
        ColumnRuleConfig merged = new ColumnRuleConfig();
        merged.type = this.type != null ? this.type : base.type;
        merged.nullRate = this.nullRate != null ? this.nullRate : base.nullRate;
        merged.unique = this.unique != null ? this.unique : base.unique;
        merged.edgeCaseRate = this.edgeCaseRate != null ? this.edgeCaseRate : base.edgeCaseRate;
        merged.mask = this.mask != null ? this.mask : base.mask;
        merged.regex = this.regex != null ? this.regex : base.regex;
        merged.start = this.start != null ? this.start : base.start;
        merged.step = this.step != null ? this.step : base.step;
        merged.format = this.format != null ? this.format : base.format;
        merged.minLength = this.minLength != null ? this.minLength : base.minLength;
        merged.maxLength = this.maxLength != null ? this.maxLength : base.maxLength;
        merged.charset = this.charset != null ? this.charset : base.charset;
        merged.values = this.values != null ? new ArrayList<>(this.values) : base.values;
        merged.min = this.min != null ? this.min : base.min;
        merged.max = this.max != null ? this.max : base.max;
        merged.scale = this.scale != null ? this.scale : base.scale;
        merged.distribution = this.distribution != null ? this.distribution : base.distribution;
        merged.mean = this.mean != null ? this.mean : base.mean;
        merged.stdDev = this.stdDev != null ? this.stdDev : base.stdDev;
        merged.median = this.median != null ? this.median : base.median;
        merged.p10 = this.p10 != null ? this.p10 : base.p10;
        merged.p90 = this.p90 != null ? this.p90 : base.p90;
        merged.alpha = this.alpha != null ? this.alpha : base.alpha;
        merged.beta = this.beta != null ? this.beta : base.beta;
        merged.dispersion = this.dispersion != null ? this.dispersion : base.dispersion;
        merged.zeroRate = this.zeroRate != null ? this.zeroRate : base.zeroRate;
        merged.quantiles = this.quantiles != null ? new ArrayList<>(this.quantiles) : base.quantiles;
        merged.whatIf = this.whatIf != null ? this.whatIf : base.whatIf;
        merged.seasonalPattern = this.seasonalPattern != null ? this.seasonalPattern : base.seasonalPattern;
        merged.startDate = this.startDate != null ? this.startDate : base.startDate;
        merged.endDate = this.endDate != null ? this.endDate : base.endDate;
        merged.businessDaysOnly = this.businessDaysOnly != null ? this.businessDaysOnly : base.businessDaysOnly;
        merged.afterColumn = this.afterColumn != null ? this.afterColumn : base.afterColumn;
        merged.minDays = this.minDays != null ? this.minDays : base.minDays;
        merged.maxDays = this.maxDays != null ? this.maxDays : base.maxDays;
        merged.asNumber = this.asNumber != null ? this.asNumber : base.asNumber;
        merged.payloadFormat = this.payloadFormat != null ? this.payloadFormat : base.payloadFormat;
        merged.payloadTemplate = this.payloadTemplate != null ? this.payloadTemplate : base.payloadTemplate;
        merged.provider = this.provider != null ? this.provider : base.provider;
        merged.expression = this.expression != null ? this.expression : base.expression;
        merged.when = this.when != null ? this.when : base.when;
        merged.thenRule = this.thenRule != null ? this.thenRule : base.thenRule;
        merged.cases = this.cases != null ? new ArrayList<>(this.cases) : base.cases;
        merged.elseRule = this.elseRule != null ? this.elseRule : base.elseRule;
        merged.variants = this.variants != null ? new ArrayList<>(this.variants) : base.variants;
        merged.inputColumn = this.inputColumn != null ? this.inputColumn : base.inputColumn;
        merged.brackets = this.brackets != null ? new ArrayList<>(this.brackets) : base.brackets;
        merged.customRuleType = this.customRuleType != null ? this.customRuleType : base.customRuleType;
        merged.customRuleParams = this.customRuleParams != null
                ? new LinkedHashMap<>(this.customRuleParams)
                : (base.customRuleParams != null ? new LinkedHashMap<>(base.customRuleParams) : null);
        merged.constantValue = this.constantValue != null ? this.constantValue : base.constantValue;
        return merged;
    }

    public String getTemplate() { return template; }
    public void setTemplate(String template) { this.template = template; }
    public GeneratorType getType() { return type; }
    public void setType(GeneratorType type) { this.type = type; }
    public Double getNullRate() { return nullRate; }
    public void setNullRate(Double nullRate) { this.nullRate = nullRate; }
    public Boolean getUnique() { return unique; }
    public void setUnique(Boolean unique) { this.unique = unique; }
    public Double getEdgeCaseRate() { return edgeCaseRate; }
    public void setEdgeCaseRate(Double edgeCaseRate) { this.edgeCaseRate = edgeCaseRate; }
    public String getMask() { return mask; }
    public void setMask(String mask) { this.mask = mask; }
    public String getRegex() { return regex; }
    public void setRegex(String regex) { this.regex = regex; }
    public Long getStart() { return start; }
    public void setStart(Long start) { this.start = start; }
    public Long getStep() { return step; }
    public void setStep(Long step) { this.step = step; }
    public String getFormat() { return format; }
    public void setFormat(String format) { this.format = format; }
    public Integer getMinLength() { return minLength; }
    public void setMinLength(Integer minLength) { this.minLength = minLength; }
    public Integer getMaxLength() { return maxLength; }
    public void setMaxLength(Integer maxLength) { this.maxLength = maxLength; }
    public String getCharset() { return charset; }
    public void setCharset(String charset) { this.charset = charset; }
    public List<WeightedValue> getValues() { return values; }
    public void setValues(List<WeightedValue> values) { this.values = values; }
    public BigDecimal getMin() { return min; }
    public void setMin(BigDecimal min) { this.min = min; }
    public BigDecimal getMax() { return max; }
    public void setMax(BigDecimal max) { this.max = max; }
    public Integer getScale() { return scale; }
    public void setScale(Integer scale) { this.scale = scale; }
    public String getDistribution() { return distribution; }
    public void setDistribution(String distribution) { this.distribution = distribution; }
    public BigDecimal getMean() { return mean; }
    public void setMean(BigDecimal mean) { this.mean = mean; }
    public BigDecimal getStdDev() { return stdDev; }
    public void setStdDev(BigDecimal stdDev) { this.stdDev = stdDev; }
    public BigDecimal getMedian() { return median; }
    public void setMedian(BigDecimal median) { this.median = median; }
    public BigDecimal getP10() { return p10; }
    public void setP10(BigDecimal p10) { this.p10 = p10; }
    public BigDecimal getP90() { return p90; }
    public void setP90(BigDecimal p90) { this.p90 = p90; }
    public Double getAlpha() { return alpha; }
    public void setAlpha(Double alpha) { this.alpha = alpha; }
    public Double getBeta() { return beta; }
    public void setBeta(Double beta) { this.beta = beta; }
    public Double getDispersion() { return dispersion; }
    public void setDispersion(Double dispersion) { this.dispersion = dispersion; }
    public Double getZeroRate() { return zeroRate; }
    public void setZeroRate(Double zeroRate) { this.zeroRate = zeroRate; }
    public List<QuantilePoint> getQuantiles() { return quantiles; }
    public void setQuantiles(List<QuantilePoint> quantiles) {
        this.quantiles = quantiles == null ? null : new ArrayList<>(quantiles);
    }
    public WhatIfOverlay getWhatIf() { return whatIf; }
    public void setWhatIf(WhatIfOverlay whatIf) { this.whatIf = whatIf; }
    public SeasonalPatternConfig getSeasonalPattern() { return seasonalPattern; }
    public void setSeasonalPattern(SeasonalPatternConfig seasonalPattern) { this.seasonalPattern = seasonalPattern; }
    public String getStartDate() { return startDate; }
    public void setStartDate(String startDate) { this.startDate = startDate; }
    public String getEndDate() { return endDate; }
    public void setEndDate(String endDate) { this.endDate = endDate; }
    public Boolean getBusinessDaysOnly() { return businessDaysOnly; }
    public void setBusinessDaysOnly(Boolean businessDaysOnly) { this.businessDaysOnly = businessDaysOnly; }
    public String getAfterColumn() { return afterColumn; }
    public void setAfterColumn(String afterColumn) { this.afterColumn = afterColumn; }
    public Integer getMinDays() { return minDays; }
    public void setMinDays(Integer minDays) { this.minDays = minDays; }
    public Integer getMaxDays() { return maxDays; }
    public void setMaxDays(Integer maxDays) { this.maxDays = maxDays; }
    public Boolean getAsNumber() { return asNumber; }
    public void setAsNumber(Boolean asNumber) { this.asNumber = asNumber; }
    public String getPayloadFormat() { return payloadFormat; }
    public void setPayloadFormat(String payloadFormat) { this.payloadFormat = payloadFormat; }
    public String getPayloadTemplate() { return payloadTemplate; }
    public void setPayloadTemplate(String payloadTemplate) { this.payloadTemplate = payloadTemplate; }
    public String getProvider() { return provider; }
    public void setProvider(String provider) { this.provider = provider; }
    public String getExpression() { return expression; }
    public void setExpression(String expression) { this.expression = expression; }
    public String getWhen() { return when; }
    public void setWhen(String when) { this.when = when; }
    public ColumnRuleConfig getThenRule() { return thenRule; }
    public void setThenRule(ColumnRuleConfig thenRule) { this.thenRule = thenRule; }
    public List<ConditionalBranch> getCases() { return cases; }
    public void setCases(List<ConditionalBranch> cases) { this.cases = cases; }
    public ColumnRuleConfig getElseRule() { return elseRule; }
    public void setElseRule(ColumnRuleConfig elseRule) { this.elseRule = elseRule; }
    public List<WeightedVariant> getVariants() { return variants; }
    public void setVariants(List<WeightedVariant> variants) { this.variants = variants; }
    public String getInputColumn() { return inputColumn; }
    public void setInputColumn(String inputColumn) { this.inputColumn = inputColumn; }
    public List<BracketTier> getBrackets() { return brackets; }
    public void setBrackets(List<BracketTier> brackets) {
        this.brackets = brackets == null ? null : new ArrayList<>(brackets);
    }
    public String getCustomRuleType() { return customRuleType; }
    public void setCustomRuleType(String customRuleType) { this.customRuleType = customRuleType; }
    public Map<String, Object> getCustomRuleParams() { return customRuleParams; }
    public void setCustomRuleParams(Map<String, Object> customRuleParams) {
        this.customRuleParams = customRuleParams == null ? null : new LinkedHashMap<>(customRuleParams);
    }
    public Object getConstantValue() { return constantValue; }
    public void setConstantValue(Object constantValue) { this.constantValue = constantValue; }
}
