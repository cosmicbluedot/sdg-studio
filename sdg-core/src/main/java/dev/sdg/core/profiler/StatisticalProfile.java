package dev.sdg.core.profiler;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.stats.ZcdpBudgetLedger.ZcdpReceipt;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.*;

/**
 * Versioned, portable, zero-PII statistical summary artifact ({@code profile.json}) produced by
 * {@link ZeroPiiJdbcProfiler} or {@link CsvProfileExtractor} and consumed by {@link ProfileApplier}.
 * <p>
 * Designed for air-gapped enterprise workflows: only aggregate counts, quantiles, distribution fits,
 * {@code k}-anonymity-filtered low-cardinality histograms (never for suppressed PII columns),
 * normalized temporal seasonality weights, latent correlation estimates, co-nullability groups,
 * parent-child cardinality summaries, conditional categorical counts, and lag-1 autocorrelation
 * estimates are ever serialized. Zero raw rows or unredacted PII values are stored here.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record StatisticalProfile(
        int schemaVersion,
        String generatedAt,
        String sourceKind,
        String dialect,
        PrivacySettings privacy,
        List<TableStatProfile> tables,
        List<PiiFinding> piiFindings,
        List<String> notes,
        PrivacyProfileEnvelope privacyEnvelope
) {
    public static final int CURRENT_SCHEMA_VERSION = 1;
    public static final String CURRENT_PRIVACY_ALGORITHM_VERSION = "zcdp-cks20-v1";
    public static final String SUPPRESSED_BUCKET = "__OTHER__";

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    public StatisticalProfile {
        if (schemaVersion <= 0) schemaVersion = CURRENT_SCHEMA_VERSION;
        generatedAt = (generatedAt == null || generatedAt.isBlank()) ? Instant.now().toString() : generatedAt;
        sourceKind = (sourceKind == null || sourceKind.isBlank()) ? "UNKNOWN" : sourceKind.trim().toUpperCase(Locale.ROOT);
        privacy = privacy == null ? PrivacySettings.defaults() : privacy;
        tables = tables == null ? List.of() : List.copyOf(tables);
        piiFindings = piiFindings == null ? List.of() : List.copyOf(piiFindings);
        notes = notes == null ? List.of() : List.copyOf(notes);
    }

    /** Backward-compatible 8-argument constructor preserving all legacy callers. */
    public StatisticalProfile(
            int schemaVersion,
            String generatedAt,
            String sourceKind,
            String dialect,
            PrivacySettings privacy,
            List<TableStatProfile> tables,
            List<PiiFinding> piiFindings,
            List<String> notes
    ) {
        this(schemaVersion, generatedAt, sourceKind, dialect, privacy, tables, piiFindings, notes, null);
    }

    /** Trust tier attesting how privacy guarantees on a {@link StatisticalProfile} were produced. */
    public enum PrivacyTrustTier {
        SERVER_ENFORCED_ZCDP,
        CLIENT_SELF_ATTESTED_ZCDP,
        UNVERIFIED_CLIENT_IMPORT,
        NON_DP_SUMMARY
    }

    /** Immutable privacy provenance envelope recording trust tier, zCDP receipt, and algorithm version. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PrivacyProfileEnvelope(
            PrivacyTrustTier trustTier,
            ZcdpReceipt zcdpReceipt,
            String algorithmVersion
    ) {
        public PrivacyProfileEnvelope {
            trustTier = trustTier == null ? PrivacyTrustTier.UNVERIFIED_CLIENT_IMPORT : trustTier;
            algorithmVersion = (algorithmVersion == null || algorithmVersion.isBlank())
                    ? CURRENT_PRIVACY_ALGORITHM_VERSION
                    : algorithmVersion;
        }

        public static PrivacyProfileEnvelope serverEnforcedZcdp(ZcdpReceipt receipt) {
            return new PrivacyProfileEnvelope(
                    PrivacyTrustTier.SERVER_ENFORCED_ZCDP,
                    Objects.requireNonNull(receipt, "receipt must not be null"),
                    CURRENT_PRIVACY_ALGORITHM_VERSION
            );
        }

        public static PrivacyProfileEnvelope nonDpSummary() {
            return new PrivacyProfileEnvelope(
                    PrivacyTrustTier.NON_DP_SUMMARY,
                    null,
                    CURRENT_PRIVACY_ALGORITHM_VERSION
            );
        }

        public static PrivacyProfileEnvelope unverifiedImport() {
            return new PrivacyProfileEnvelope(
                    PrivacyTrustTier.UNVERIFIED_CLIENT_IMPORT,
                    null,
                    CURRENT_PRIVACY_ALGORITHM_VERSION
            );
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PrivacySettings(
            boolean differentialPrivacyEnabled,
            Double epsilon,
            int kAnonymityThreshold,
            int maxEnumCardinality,
            int maxSampleRowsPerTable,
            boolean suppressPiiHistograms,
            long seed
    ) {
        public PrivacySettings {
            if (differentialPrivacyEnabled) {
                if (epsilon != null && Double.isFinite(epsilon) && epsilon > 0.0) {
                    epsilon = Math.clamp(epsilon, 0.1, 100.0);
                }
            } else if (epsilon != null && (!Double.isFinite(epsilon) || epsilon <= 0.0)) {
                epsilon = null;
            }
            kAnonymityThreshold = Math.clamp(kAnonymityThreshold, 0, 10_000);
            maxEnumCardinality = Math.clamp(maxEnumCardinality <= 0 ? 25 : maxEnumCardinality, 2, 100);
            maxSampleRowsPerTable = Math.clamp(maxSampleRowsPerTable <= 0 ? 5_000 : maxSampleRowsPerTable, 50, 25_000);
        }

        @JsonCreator
        public static PrivacySettings fromJson(
                @JsonProperty("differentialPrivacyEnabled") Boolean differentialPrivacyEnabled,
                @JsonProperty("epsilon") @JsonAlias("differentialPrivacyEpsilon") Double epsilon,
                @JsonProperty("kAnonymityThreshold") Integer kAnonymityThreshold,
                @JsonProperty("maxEnumCardinality") @JsonAlias("maxCategoriesPerColumn") Integer maxEnumCardinality,
                @JsonProperty("maxSampleRowsPerTable") Integer maxSampleRowsPerTable,
                @JsonProperty("suppressPiiHistograms") Boolean suppressPiiHistograms,
                @JsonProperty("seed") Long seed
        ) {
            boolean dpEnabled = differentialPrivacyEnabled != null
                    ? differentialPrivacyEnabled
                    : (epsilon != null && Double.isFinite(epsilon) && epsilon > 0.0);
            return new PrivacySettings(
                    dpEnabled,
                    epsilon,
                    kAnonymityThreshold != null ? kAnonymityThreshold : 5,
                    maxEnumCardinality != null ? maxEnumCardinality : 25,
                    maxSampleRowsPerTable != null ? maxSampleRowsPerTable : 5_000,
                    suppressPiiHistograms == null || suppressPiiHistograms,
                    seed != null ? seed : 42L
            );
        }

        public static PrivacySettings defaults() {
            return new PrivacySettings(false, null, 5, 25, 5_000, true, 42L);
        }

        public static PrivacySettings withDifferentialPrivacy(double epsilon, int kThreshold, int maxSampleRows, long seed) {
            return new PrivacySettings(true, epsilon, kThreshold, 25, maxSampleRows, true, seed);
        }

        @JsonIgnore
        public double effectiveEpsilon() {
            return epsilon != null ? epsilon : 2.0;
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PiiFinding(
            String table,
            String column,
            DataMasker.MaskStrategy strategy,
            String category,
            String sensitivity,
            double confidence,
            String source,
            String reason,
            String suggestedGeneratorType,
            String suggestedProvider
    ) {
        public PiiFinding {
            Objects.requireNonNull(table, "table must not be null");
            Objects.requireNonNull(column, "column must not be null");
            strategy = strategy == null ? DataMasker.MaskStrategy.HASH_PRESERVE_FORMAT : strategy;
            category = (category == null || category.isBlank()) ? "IDENTITY" : category.toUpperCase(Locale.ROOT);
            sensitivity = (sensitivity == null || sensitivity.isBlank()) ? "MEDIUM" : sensitivity.toUpperCase(Locale.ROOT);
            confidence = Math.round(Math.clamp(confidence, 0.0, 1.0) * 100.0) / 100.0;
            source = (source == null || source.isBlank()) ? "NAME" : source.toUpperCase(Locale.ROOT);
            reason = reason == null ? "" : reason;
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TableStatProfile(
            String table,
            long rowCount,
            long profiledRows,
            List<ColumnStatProfile> columns,
            List<CorrelationEstimate> correlations,
            List<NullGroupEstimate> nullGroups,
            List<CardinalityEstimate> cardinalities,
            List<CategoricalDepEstimate> categoricalDeps,
            List<TimeSeriesEstimate> timeSeries,
            List<JoinSketchEstimate> joinSketches
    ) {
        public TableStatProfile(
                String table,
                long rowCount,
                long profiledRows,
                List<ColumnStatProfile> columns,
                List<CorrelationEstimate> correlations,
                List<NullGroupEstimate> nullGroups,
                List<CardinalityEstimate> cardinalities,
                List<CategoricalDepEstimate> categoricalDeps,
                List<TimeSeriesEstimate> timeSeries
        ) {
            this(table, rowCount, profiledRows, columns, correlations, nullGroups,
                    cardinalities, categoricalDeps, timeSeries, List.of());
        }

        public TableStatProfile {
            Objects.requireNonNull(table, "table must not be null");
            rowCount = Math.max(0L, rowCount);
            profiledRows = Math.max(0L, profiledRows);
            columns = columns == null ? List.of() : List.copyOf(columns);
            correlations = correlations == null ? List.of() : List.copyOf(correlations);
            nullGroups = nullGroups == null ? List.of() : List.copyOf(nullGroups);
            cardinalities = cardinalities == null ? List.of() : List.copyOf(cardinalities);
            categoricalDeps = categoricalDeps == null ? List.of() : List.copyOf(categoricalDeps);
            timeSeries = timeSeries == null ? List.of() : List.copyOf(timeSeries);
            joinSketches = joinSketches == null ? List.of() : List.copyOf(joinSketches);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ColumnStatProfile(
            String column,
            String logicalType,
            long nonNullCount,
            double nullRate,
            long distinctCount,
            Double zeroRate,
            Double min,
            Double max,
            Double mean,
            Double stdDev,
            List<ColumnRuleConfig.QuantilePoint> quantiles,
            String recommendedDistribution,
            Double fitScorePct,
            Map<String, Long> categoryCounts,
            String minDate,
            String maxDate,
            List<Double> dayOfWeekWeights,
            List<Double> monthOfYearWeights,
            List<Double> hourOfDayWeights,
            String detectedPiiStrategy,
            boolean histogramSuppressed
    ) {
        public ColumnStatProfile {
            Objects.requireNonNull(column, "column must not be null");
            nonNullCount = Math.max(0L, nonNullCount);
            nullRate = Math.clamp(Double.isFinite(nullRate) ? nullRate : 0.0, 0.0, 1.0);
            distinctCount = Math.max(0L, distinctCount);
            if (zeroRate != null) {
                zeroRate = Math.clamp(Double.isFinite(zeroRate) ? zeroRate : 0.0, 0.0, 1.0);
            }
            if (quantiles != null) quantiles = List.copyOf(quantiles);
            if (histogramSuppressed) {
                // Hard invariant: never serialize category buckets when suppressed
                categoryCounts = null;
            } else if (categoryCounts != null) {
                categoryCounts = Collections.unmodifiableMap(new LinkedHashMap<>(categoryCounts));
            }
            if (dayOfWeekWeights != null) dayOfWeekWeights = List.copyOf(dayOfWeekWeights);
            if (monthOfYearWeights != null) monthOfYearWeights = List.copyOf(monthOfYearWeights);
            if (hourOfDayWeights != null) hourOfDayWeights = List.copyOf(hourOfDayWeights);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CorrelationEstimate(
            String columnA,
            String columnB,
            double r,
            long pairCount,
            boolean crossTable,
            Double tailDegreesOfFreedom
    ) {
        public CorrelationEstimate(
                String columnA,
                String columnB,
                double r,
                long pairCount,
                boolean crossTable
        ) {
            this(columnA, columnB, r, pairCount, crossTable, null);
        }

        public CorrelationEstimate {
            r = Math.round(Math.clamp(Double.isFinite(r) ? r : 0.0, -0.99, 0.99) * 1000.0) / 1000.0;
            pairCount = Math.max(0L, pairCount);
            if (tailDegreesOfFreedom != null && (!Double.isFinite(tailDegreesOfFreedom)
                    || tailDegreesOfFreedom <= 2.0 || tailDegreesOfFreedom > 200.0)) {
                tailDegreesOfFreedom = null;
            }
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record NullGroupEstimate(
            List<String> columns,
            double coNullRate,
            double jaccard,
            long support
    ) {
        public NullGroupEstimate {
            columns = columns == null ? List.of() : List.copyOf(columns);
            coNullRate = Math.round(Math.clamp(coNullRate, 0.0, 1.0) * 1000.0) / 1000.0;
            jaccard = Math.round(Math.clamp(jaccard, 0.0, 1.0) * 1000.0) / 1000.0;
            support = Math.max(0L, support);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CardinalityEstimate(
            String parentTable,
            List<String> fkColumns,
            int min,
            int max,
            double mean,
            double variance,
            String recommendedDistribution,
            Double dispersion,
            long parentCount
    ) {
        public CardinalityEstimate {
            fkColumns = fkColumns == null ? List.of() : List.copyOf(fkColumns);
            min = Math.max(0, min);
            max = Math.max(min, max);
            mean = Math.max(0.0, mean);
            variance = Math.max(0.0, variance);
            parentCount = Math.max(0L, parentCount);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record JoinSketchEstimate(
            String parentTable,
            List<String> fkColumns,
            long distinctChildFkValues,
            long distinctParentPkValues,
            long nullFkCount,
            double matchedChildRowRatio,
            double fanoutP50,
            double fanoutP95,
            double fanoutMax
    ) {
        public JoinSketchEstimate {
            fkColumns = fkColumns == null ? List.of() : List.copyOf(fkColumns);
            distinctChildFkValues = Math.max(0L, distinctChildFkValues);
            distinctParentPkValues = Math.max(0L, distinctParentPkValues);
            nullFkCount = Math.max(0L, nullFkCount);
            matchedChildRowRatio = Math.clamp(Double.isFinite(matchedChildRowRatio) ? matchedChildRowRatio : 0.0, 0.0, 1.0);
            fanoutP50 = Math.max(0.0, Double.isFinite(fanoutP50) ? fanoutP50 : 0.0);
            fanoutP95 = Math.max(fanoutP50, Double.isFinite(fanoutP95) ? fanoutP95 : fanoutP50);
            fanoutMax = Math.max(fanoutP95, Double.isFinite(fanoutMax) ? fanoutMax : fanoutP95);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record CategoricalDepEstimate(
            List<String> givenColumns,
            String targetColumn,
            Map<String, Map<String, Long>> conditionalCounts,
            double cramersV,
            long support
    ) {
        public CategoricalDepEstimate {
            givenColumns = givenColumns == null ? List.of() : List.copyOf(givenColumns);
            Map<String, Map<String, Long>> copy = new LinkedHashMap<>();
            if (conditionalCounts != null) {
                for (Map.Entry<String, Map<String, Long>> e : conditionalCounts.entrySet()) {
                    if (e.getKey() != null && e.getValue() != null) {
                        copy.put(e.getKey(), Collections.unmodifiableMap(new LinkedHashMap<>(e.getValue())));
                    }
                }
            }
            conditionalCounts = Collections.unmodifiableMap(copy);
            cramersV = Math.round(Math.clamp(cramersV, 0.0, 1.0) * 1000.0) / 1000.0;
            support = Math.max(0L, support);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TimeSeriesEstimate(
            String column,
            String partitionBy,
            double lag1Autocorrelation,
            double meanDelta,
            double shockStdDev,
            long pairCount
    ) {
        public TimeSeriesEstimate {
            lag1Autocorrelation = Math.round(Math.clamp(lag1Autocorrelation, -0.99, 0.99) * 1000.0) / 1000.0;
            shockStdDev = Math.max(0.0, shockStdDev);
            pairCount = Math.max(0L, pairCount);
        }
    }

    public String toJson() {
        return JSON_MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(this);
    }

    public static StatisticalProfile fromJson(String json) {
        if (json == null || json.isBlank()) {
            throw new IllegalArgumentException("Profile JSON must not be blank");
        }
        return JSON_MAPPER.readValue(json, StatisticalProfile.class);
    }

    /**
     * Clamps an untrusted client-supplied {@link StatisticalProfile} so it can never retain or
     * claim {@link PrivacyTrustTier#SERVER_ENFORCED_ZCDP}. Preserves any {@code zcdpReceipt} and
     * {@code algorithmVersion} for audit visibility while downgrading trust tier appropriately.
     */
    public static StatisticalProfile clampUntrustedImport(StatisticalProfile profile) {
        if (profile == null) {
            return null;
        }
        PrivacySettings p = profile.privacy();
        PrivacyProfileEnvelope env = profile.privacyEnvelope();
        boolean validDpSettings = p != null
                && p.differentialPrivacyEnabled()
                && p.epsilon() != null
                && Double.isFinite(p.epsilon())
                && p.epsilon() > 0.0
                && p.suppressPiiHistograms()
                && p.kAnonymityThreshold() >= 2;

        PrivacyTrustTier clampedTier;
        if (env == null) {
            clampedTier = (p == null || !p.differentialPrivacyEnabled())
                    ? PrivacyTrustTier.NON_DP_SUMMARY
                    : PrivacyTrustTier.UNVERIFIED_CLIENT_IMPORT;
        } else if (env.trustTier() == PrivacyTrustTier.SERVER_ENFORCED_ZCDP) {
            clampedTier = PrivacyTrustTier.UNVERIFIED_CLIENT_IMPORT;
        } else if (env.trustTier() == PrivacyTrustTier.CLIENT_SELF_ATTESTED_ZCDP) {
            clampedTier = validDpSettings
                    ? PrivacyTrustTier.CLIENT_SELF_ATTESTED_ZCDP
                    : PrivacyTrustTier.UNVERIFIED_CLIENT_IMPORT;
        } else {
            clampedTier = env.trustTier();
        }

        PrivacyProfileEnvelope clampedEnv = new PrivacyProfileEnvelope(
                clampedTier,
                env != null ? env.zcdpReceipt() : null,
                env != null ? env.algorithmVersion() : null
        );
        return new StatisticalProfile(
                profile.schemaVersion(),
                profile.generatedAt(),
                profile.sourceKind(),
                profile.dialect(),
                profile.privacy(),
                profile.tables(),
                profile.piiFindings(),
                profile.notes(),
                clampedEnv
        );
    }

    /** Returns a copy of this profile clamped as an untrusted client import. */
    public StatisticalProfile asUntrustedClientImport() {
        return clampUntrustedImport(this);
    }
}
