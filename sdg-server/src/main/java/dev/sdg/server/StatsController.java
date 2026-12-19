package dev.sdg.server;

import dev.sdg.core.config.ColumnRuleConfig;
import dev.sdg.core.config.LinkedColumnsConfig;
import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.ValidationIssue;
import dev.sdg.core.generator.DynamicDateParser;
import dev.sdg.core.stats.*;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.time.LocalDate;
import java.util.*;

/**
 * REST endpoints powering live statistical curve previews, bivariate copula scatter previews,
 * nearest-PSD correlation matrix repair, structured live draft validation, and 1-click quick fixes.
 * All preview endpoints run directly on the exact {@code dev.sdg.core.stats} math engine so UI
 * visualizations never drift from generation behavior.
 */
@RestController
@RequestMapping("/api")
public class StatsController {

    private final WorkspaceService workspaceService;

    public StatsController(WorkspaceService workspaceService) {
        this.workspaceService = workspaceService;
    }

    public record CurvePreviewRequest(
            ColumnRuleConfig rule,
            Double min,
            Double max,
            String logicalType,
            Integer buckets,
            Integer sampleCount,
            Long seed
    ) {}

    public record CurvePreviewResponse(
            String distribution,
            boolean temporal,
            List<UnivariateDistribution.CurvePoint> points,
            List<String> samples,
            UnivariateDistribution.SummaryStats summary
    ) {}

    public record ScatterPreviewRequest(
            ColumnRuleConfig ruleX,
            Double minX,
            Double maxX,
            ColumnRuleConfig ruleY,
            Double minY,
            Double maxY,
            double r,
            Double tailDegreesOfFreedom,
            Integer count,
            Long seed
    ) {}

    public record FitSamplesRequest(
            List<Double> samples,
            Boolean discrete
    ) {}

    public record FitSamplesResponse(
            String recommendedDistribution,
            String explanation,
            double fitScorePct,
            double ksDistance,
            ColumnRuleConfig suggestedRule
    ) {}

    public record DriftPreviewRequest(
            Double min,
            Double max,
            Double start,
            Double anchor,
            Double autocorrelation,
            Double driftPerStep,
            Double driftPctPerStep,
            Double shockStdDev,
            Integer steps,
            Integer paths,
            Long seed
    ) {}

    public record DriftPreviewResponse(
            double min,
            double max,
            double start,
            List<double[]> paths
    ) {}

    public record ScatterPreviewResponse(
            List<ConditionalGaussianCopula.ScatterPoint> points,
            double targetR,
            double observedR,
            UnivariateDistribution.SummaryStats summaryX,
            UnivariateDistribution.SummaryStats summaryY
    ) {}

    public record RepairMatrixRequest(
            List<String> variables,
            List<LinkedColumnsConfig.CorrelationPair> correlations
    ) {}

    public record RepairMatrixResponse(
            boolean wasModified,
            double maxDelta,
            List<LinkedColumnsConfig.CorrelationPair> correlations
    ) {}

    public record ApplyFixRequest(
            ProjectConfig config,
            ValidationIssue.QuickFix quickFix
    ) {}

    @PostMapping("/stats/preview-curve")
    public CurvePreviewResponse previewCurve(@RequestBody CurvePreviewRequest req) {
        ColumnRuleConfig rule = req.rule() != null ? req.rule() : new ColumnRuleConfig();
        String logicalType = req.logicalType() != null ? req.logicalType().trim().toUpperCase(Locale.ROOT) : "DECIMAL";
        boolean isTemporal = "DATE".equals(logicalType) || "TIMESTAMP".equals(logicalType);
        int buckets = req.buckets() != null ? Math.clamp(req.buckets(), 8, 48) : 28;
        int sampleCount = req.sampleCount() != null ? Math.clamp(req.sampleCount(), 1, 12) : 6;
        long seed = req.seed() != null ? req.seed() : 42L;
        SplittableRandom rng = new SplittableRandom(seed);

        if (isTemporal) {
            LocalDate ref = LocalDate.now();
            LocalDate start = (rule.getStartDate() != null && !rule.getStartDate().contains("#") && DynamicDateParser.isValid(rule.getStartDate()))
                    ? DynamicDateParser.parseDate(rule.getStartDate(), ref)
                    : LocalDate.of(2024, 1, 1);
            LocalDate end = (rule.getEndDate() != null && !rule.getEndDate().contains("#") && DynamicDateParser.isValid(rule.getEndDate()))
                    ? DynamicDateParser.parseDate(rule.getEndDate(), ref)
                    : LocalDate.of(2026, 12, 31);
            if (start.isAfter(end)) { LocalDate tmp = start; start = end; end = tmp; }
            String distName = DistributionFactory.normalizeName(rule.getDistribution());
            boolean bizOnly = Boolean.TRUE.equals(rule.getBusinessDaysOnly());

            SeasonalTemporalDistribution seasonal = "SEASONAL".equals(distName)
                    ? SeasonalTemporalDistribution.create(start, end, rule.getSeasonalPattern(), bizOnly, ref)
                    : SeasonalTemporalDistribution.create(start, end, null, bizOnly, ref);

            List<UnivariateDistribution.CurvePoint> pts = seasonal.previewBuckets(buckets);
            if ("RECENT_WEIGHTED".equals(distName) && pts.size() > 1) {
                List<UnivariateDistribution.CurvePoint> rec = new ArrayList<>(pts.size());
                int n = pts.size();
                for (int i = 0; i < n; i++) {
                    double frac = (double) i / (n - 1);
                    double density = Math.round(Math.exp(-3.5 * (1.0 - frac)) * 10_000.0) / 10_000.0;
                    rec.add(new UnivariateDistribution.CurvePoint(pts.get(i).x(), pts.get(i).label(), density));
                }
                pts = rec;
            }
            List<String> samples = new ArrayList<>(sampleCount);
            long span = Math.max(1L, java.time.temporal.ChronoUnit.DAYS.between(start, end) + 1L);
            for (int i = 0; i < sampleCount; i++) {
                if ("RECENT_WEIGHTED".equals(distName) && span > 1) {
                    double u = Math.max(1e-9, rng.nextDouble());
                    double backFrac = Math.min(1.0, -Math.log(u) / 3.5);
                    long off = Math.clamp(Math.round((1.0 - backFrac) * (span - 1)), 0L, span - 1);
                    samples.add(start.plusDays(off).toString());
                } else if ("TIMESTAMP".equals(logicalType) && "SEASONAL".equals(distName)) {
                    samples.add(seasonal.sampleDateTime(rng).toString().replace('T', ' '));
                } else {
                    samples.add(seasonal.sampleDate(rng).toString());
                }
            }
            return new CurvePreviewResponse(distName, true, pts, samples, null);
        }

        double lo = req.min() != null ? req.min() : (rule.getMin() != null ? rule.getMin().doubleValue() : 0.0);
        double hi = req.max() != null ? req.max() : (rule.getMax() != null ? rule.getMax().doubleValue() : 10_000.0);
        if (lo > hi) { double tmp = lo; lo = hi; hi = tmp; }
        UnivariateDistribution dist = DistributionFactory.fromRule(rule, lo, hi);
        List<UnivariateDistribution.CurvePoint> pts = dist.previewDensity(buckets);
        boolean isInt = "INTEGER".equals(logicalType) || "BIGINT".equals(logicalType);
        List<String> samples = new ArrayList<>(sampleCount);
        for (int i = 0; i < sampleCount; i++) {
            double v = dist.sample(rng);
            samples.add(isInt ? Long.toString(Math.round(v)) : UnivariateDistribution.formatCompact(v));
        }
        return new CurvePreviewResponse(dist.name(), false, pts, samples, dist.summary());
    }

    @PostMapping("/stats/preview-scatter")
    public ScatterPreviewResponse previewScatter(@RequestBody ScatterPreviewRequest req) {
        ColumnRuleConfig rx = req.ruleX() != null ? req.ruleX() : new ColumnRuleConfig();
        ColumnRuleConfig ry = req.ruleY() != null ? req.ruleY() : new ColumnRuleConfig();
        double loX = req.minX() != null ? req.minX() : (rx.getMin() != null ? rx.getMin().doubleValue() : 0.0);
        double hiX = req.maxX() != null ? req.maxX() : (rx.getMax() != null ? rx.getMax().doubleValue() : 100.0);
        double loY = req.minY() != null ? req.minY() : (ry.getMin() != null ? ry.getMin().doubleValue() : 0.0);
        double hiY = req.maxY() != null ? req.maxY() : (ry.getMax() != null ? ry.getMax().doubleValue() : 100.0);
        if (loX >= hiX) { loX = 0.0; hiX = 100.0; }
        if (loY >= hiY) { loY = 0.0; hiY = 100.0; }
        UnivariateDistribution dx = DistributionFactory.fromRule(rx, loX, hiX);
        UnivariateDistribution dy = DistributionFactory.fromRule(ry, loY, hiY);
        int count = req.count() != null ? Math.clamp(req.count(), 30, 300) : 120;
        long seed = req.seed() != null ? req.seed() : 1337L;
        List<ConditionalGaussianCopula.ScatterPoint> pts =
                ConditionalGaussianCopula.previewBivariateScatter(dx, dy, req.r(), count, seed, req.tailDegreesOfFreedom());
        double[] xs = new double[pts.size()];
        double[] ys = new double[pts.size()];
        for (int i = 0; i < pts.size(); i++) {
            xs[i] = pts.get(i).x();
            ys[i] = pts.get(i).y();
        }
        double obsR = Math.round(StatisticalFidelityMonitor.estimateGaussianCorrelation(xs, ys, pts.size()) * 100.0) / 100.0;
        return new ScatterPreviewResponse(pts, req.r(), obsR, dx.summary(), dy.summary());
    }

    @PostMapping("/stats/fit-samples")
    public FitSamplesResponse fitSamples(@RequestBody FitSamplesRequest req) {
        if (req == null || req.samples() == null || req.samples().isEmpty()) {
            throw new IllegalArgumentException("samples must contain at least one numeric value");
        }
        double[] arr = req.samples().stream()
                .filter(v -> v != null && Double.isFinite(v))
                .mapToDouble(Double::doubleValue)
                .toArray();
        if (arr.length == 0) {
            throw new IllegalArgumentException("samples must contain at least one finite numeric value");
        }
        DistributionFitter.FitResult fit = DistributionFitter.fitFromSamples(arr, Boolean.TRUE.equals(req.discrete()));
        return new FitSamplesResponse(
                fit.recommendedDistribution(),
                fit.explanation(),
                fit.fitScorePct(),
                fit.ksDistance(),
                DistributionFitter.toSuggestedRule(fit)
        );
    }

    @PostMapping("/stats/preview-drift")
    public DriftPreviewResponse previewDrift(@RequestBody DriftPreviewRequest req) {
        double rawLo = req != null && req.min() != null && Double.isFinite(req.min()) ? req.min() : 0.0;
        double rawHi = req != null && req.max() != null && Double.isFinite(req.max()) ? req.max() : 1000.0;
        double lo = Math.min(rawLo, rawHi);
        double hi = Math.max(rawLo, rawHi);
        if (hi <= lo) hi = lo + 100.0;
        double start = (req != null && req.start() != null && Double.isFinite(req.start()))
                ? TimeSeriesMath.reflect(req.start(), lo, hi)
                : 0.5 * (lo + hi);
        double anchor = (req != null && req.anchor() != null && Double.isFinite(req.anchor()))
                ? TimeSeriesMath.reflect(req.anchor(), lo, hi)
                : start;
        double phi = req != null && req.autocorrelation() != null ? req.autocorrelation() : 0.85;
        double drift = req != null && req.driftPerStep() != null ? req.driftPerStep() : 0.0;
        double driftPct = req != null && req.driftPctPerStep() != null ? req.driftPctPerStep() : 0.0;
        double shock = (req != null && req.shockStdDev() != null && req.shockStdDev() > 0.0)
                ? req.shockStdDev()
                : Math.max(1e-3, (hi - lo) * 0.05);
        int paths = req != null && req.paths() != null ? req.paths() : 3;
        int steps = req != null && req.steps() != null ? req.steps() : 24;
        long seed = req != null && req.seed() != null ? req.seed() : 2026L;
        List<double[]> series = TimeSeriesMath.simulatePaths(paths, steps, start, anchor, phi, drift, driftPct, shock, lo, hi, seed);
        return new DriftPreviewResponse(lo, hi, start, series);
    }

    @PostMapping("/stats/repair-matrix")
    public RepairMatrixResponse repairMatrix(@RequestBody RepairMatrixRequest req) {
        List<String> vars = req.variables() != null ? req.variables() : List.of();
        List<LinkedColumnsConfig.CorrelationPair> pairs = req.correlations() != null ? req.correlations() : List.of();
        if (vars.size() < 2) {
            return new RepairMatrixResponse(false, 0.0, pairs);
        }
        double[][] raw = ConditionalGaussianCopula.buildRawMatrix(vars, pairs);
        MatrixMath.RepairResult res = MatrixMath.nearestCorrelationMatrix(raw);
        if (!res.wasModified()) {
            return new RepairMatrixResponse(false, 0.0, pairs);
        }
        Set<String> originalKeys = new HashSet<>();
        for (var p : pairs) {
            String a = p.getColumnA().trim().toLowerCase(Locale.ROOT);
            String b = p.getColumnB().trim().toLowerCase(Locale.ROOT);
            originalKeys.add(a.compareTo(b) <= 0 ? a + "::" + b : b + "::" + a);
        }
        List<LinkedColumnsConfig.CorrelationPair> out = new ArrayList<>();
        for (int i = 0; i < vars.size(); i++) {
            for (int j = i + 1; j < vars.size(); j++) {
                double val = Math.round(res.repaired()[i][j] * 10000.0) / 10000.0;
                String a = vars.get(i).trim().toLowerCase(Locale.ROOT);
                String b = vars.get(j).trim().toLowerCase(Locale.ROOT);
                String key = a.compareTo(b) <= 0 ? a + "::" + b : b + "::" + a;
                if (originalKeys.contains(key) || Math.abs(val) >= 0.005) {
                    out.add(new LinkedColumnsConfig.CorrelationPair(vars.get(i), vars.get(j), val));
                }
            }
        }
        return new RepairMatrixResponse(true, Math.round(res.maxDelta() * 1000.0) / 1000.0, out);
    }

    @PostMapping("/v1/projects/{name}/validate")
    public List<ValidationIssue> validateWorkspace(
            @PathVariable String name,
            @RequestBody(required = false) ProjectConfig draftConfig
    ) throws IOException {
        return workspaceService.validateConfig(name, draftConfig);
    }

    @PostMapping("/v1/projects/{name}/validate/apply-fix")
    public WorkspaceService.ApplyFixResult applyValidationFix(
            @PathVariable String name,
            @RequestBody ApplyFixRequest req
    ) throws IOException {
        if (req == null || req.quickFix() == null) {
            throw new IllegalArgumentException("quickFix is required");
        }
        return workspaceService.applyValidationFix(name, req.config(), req.quickFix());
    }
}
