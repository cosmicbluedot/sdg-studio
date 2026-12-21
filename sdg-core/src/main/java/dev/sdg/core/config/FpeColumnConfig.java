package dev.sdg.core.config;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import dev.sdg.core.api.PublicApi;

/**
 * Non-secret per-column configuration for deterministic, bijective Format-Preserving Encryption
 * ({@code FPE_*}) strategies inside {@link MaskingConfig}.
 * <p>
 * Encryption secrets are NEVER stored here; they are supplied ephemerally via
 * {@code SDG_MASK_SECRET} or the per-run {@code maskSecret} parameter.
 */
@PublicApi
@JsonInclude(JsonInclude.Include.NON_NULL)
public class FpeColumnConfig {

    public static final FpeColumnConfig EMPTY = new FpeColumnConfig();

    /**
     * Optional shared domain/tweak identifier for domain separation or cross-column linking.
     * Columns configured with the same {@code tweak} (and same master key/seed) encrypt identical
     * values to identical outputs (preserving PK/FK and cross-table joins). When blank, defaults to
     * the strategy name so identical values match across tables automatically.
     */
    private String tweak;
    /** Number of leading active characters/digits to leave unencrypted (e.g. 6-digit card BIN or 3-letter prefix). */
    private Integer preservePrefix;
    /** Number of trailing active non-check characters/digits to leave unencrypted (e.g. last 4 digits). */
    private Integer preserveSuffix;
    /** For {@code FPE_CREDIT_CARD} / {@code FPE_IBAN}, recompute check digit(s) so outputs pass Luhn / mod-97 (default {@code true}). */
    private Boolean preserveCheckDigit;
    /** Optional inclusive lower bound for {@code FPE_INTEGER} (defaults to preserving exact digit count). */
    private Long minValue;
    /** Optional inclusive upper bound for {@code FPE_INTEGER} (defaults to preserving exact digit count). */
    private Long maxValue;
    /** Optional FPE algorithm selector ({@link FpeAlgorithm#FF1} default, or {@link FpeAlgorithm#LEGACY_FEISTEL}). */
    private FpeAlgorithm algorithm;

    public FpeColumnConfig() {}

    public static FpeColumnConfig of(String tweak, Integer preservePrefix, Integer preserveSuffix) {
        FpeColumnConfig c = new FpeColumnConfig();
        c.setTweak(tweak);
        c.setPreservePrefix(preservePrefix);
        c.setPreserveSuffix(preserveSuffix);
        return c;
    }

    public String getTweak() { return tweak; }
    public void setTweak(String tweak) { this.tweak = (tweak == null || tweak.isBlank()) ? null : tweak.trim(); }
    public Integer getPreservePrefix() { return preservePrefix; }
    public void setPreservePrefix(Integer preservePrefix) {
        this.preservePrefix = preservePrefix == null ? null : Math.max(0, preservePrefix);
    }
    public Integer getPreserveSuffix() { return preserveSuffix; }
    public void setPreserveSuffix(Integer preserveSuffix) {
        this.preserveSuffix = preserveSuffix == null ? null : Math.max(0, preserveSuffix);
    }
    public Boolean getPreserveCheckDigit() { return preserveCheckDigit; }
    @JsonIgnore
    public boolean isPreserveCheckDigitEffective() { return preserveCheckDigit == null || Boolean.TRUE.equals(preserveCheckDigit); }
    public void setPreserveCheckDigit(Boolean preserveCheckDigit) { this.preserveCheckDigit = preserveCheckDigit; }
    public Long getMinValue() { return minValue; }
    public void setMinValue(Long minValue) { this.minValue = minValue; }
    public Long getMaxValue() { return maxValue; }
    public void setMaxValue(Long maxValue) { this.maxValue = maxValue; }
    public FpeAlgorithm getAlgorithm() { return algorithm; }
    public void setAlgorithm(FpeAlgorithm algorithm) { this.algorithm = algorithm; }
    @JsonIgnore
    public FpeAlgorithm effectiveAlgorithm() { return algorithm != null ? algorithm : FpeAlgorithm.FF1; }
}
