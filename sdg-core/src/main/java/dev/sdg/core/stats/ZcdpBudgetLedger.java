package dev.sdg.core.stats;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.Locale;
import java.util.Objects;

/**
 * Schema-wide zero-Concentrated Differential Privacy (zCDP) accountant (Bun &amp; Steinke, 2016).
 * <p>
 * Tracks cumulative {@code rho} expenditure across every DP query emitted during a profiling run
 * and enforces the hard invariant {@code sum(rho_i) <= rhoTotal + 1e-12}, throwing
 * {@link IllegalStateException} on any attempted budget overrun.
 * <p>
 * Conversion between {@code (epsilon, delta)}-DP and {@code rho}-zCDP uses Bun &amp; Steinke (2016)
 * Proposition 1.3:
 * <ul>
 *   <li>{@code epsilon(rho, delta) = rho + 2 * sqrt(rho * ln(1 / delta))}</li>
 *   <li>{@code rho(epsilon, delta) = (sqrt(epsilon + ln(1 / delta)) - sqrt(ln(1 / delta)))^2}</li>
 * </ul>
 */
public final class ZcdpBudgetLedger {

    public static final double DEFAULT_DELTA = 1e-6;
    public static final double BUDGET_TOLERANCE = 1e-12;
    public static final String DEFAULT_MECHANISM = "CKS20_DISCRETE_GAUSSIAN+JOINT_EXP_QUANTILES";

    private final Object lock = new Object();
    private final double rhoTotal;
    private final double delta;
    private final String mechanism;
    private double rhoSpent;
    private int queryCount;

    private ZcdpBudgetLedger(double rhoTotal, double delta, String mechanism) {
        if (!Double.isFinite(rhoTotal) || rhoTotal <= 0.0) {
            throw new IllegalArgumentException("rhoTotal must be finite and > 0");
        }
        if (!Double.isFinite(delta) || delta <= 0.0 || delta >= 1.0) {
            throw new IllegalArgumentException("delta must be finite and in (0, 1)");
        }
        this.rhoTotal = rhoTotal;
        this.delta = delta;
        this.mechanism = (mechanism == null || mechanism.isBlank()) ? DEFAULT_MECHANISM : mechanism;
    }

    /** Creates a ledger calibrated to target {@code epsilon} with {@link #DEFAULT_DELTA} ({@code 1e-6}). */
    public static ZcdpBudgetLedger fromEpsilon(double targetEpsilon) {
        return fromEpsilonDelta(targetEpsilon, DEFAULT_DELTA);
    }

    /** Creates a ledger calibrated to target {@code (epsilon, delta)}. */
    public static ZcdpBudgetLedger fromEpsilonDelta(double targetEpsilon, double delta) {
        return new ZcdpBudgetLedger(rhoFromEpsilonDelta(targetEpsilon, delta), delta, DEFAULT_MECHANISM);
    }

    /** Creates a ledger with a direct total {@code rhoTotal} budget and {@link #DEFAULT_DELTA}. */
    public static ZcdpBudgetLedger ofRho(double rhoTotal) {
        return ofRho(rhoTotal, DEFAULT_DELTA, DEFAULT_MECHANISM);
    }

    /** Creates a ledger with a direct {@code rhoTotal} and {@code delta}. */
    public static ZcdpBudgetLedger ofRho(double rhoTotal, double delta) {
        return ofRho(rhoTotal, delta, DEFAULT_MECHANISM);
    }

    /** Creates a ledger with explicit {@code rhoTotal}, {@code delta}, and mechanism descriptor. */
    public static ZcdpBudgetLedger ofRho(double rhoTotal, double delta, String mechanism) {
        return new ZcdpBudgetLedger(rhoTotal, delta, mechanism);
    }

    /** Converts target {@code (epsilon, delta)} into equivalent {@code rho}-zCDP budget. */
    public static double rhoFromEpsilonDelta(double epsilon, double delta) {
        if (!Double.isFinite(epsilon) || epsilon <= 0.0) {
            throw new IllegalArgumentException("epsilon must be finite and > 0");
        }
        if (!Double.isFinite(delta) || delta <= 0.0 || delta >= 1.0) {
            throw new IllegalArgumentException("delta must be finite and in (0, 1)");
        }
        double logInvDelta = Math.log(1.0 / delta);
        double rootDiff = Math.sqrt(epsilon + logInvDelta) - Math.sqrt(logInvDelta);
        return rootDiff * rootDiff;
    }

    /** Converts cumulative {@code rho}-zCDP expenditure to {@code (epsilon, delta)}-DP. */
    public static double epsilonFromRhoDelta(double rho, double delta) {
        if (!Double.isFinite(rho) || rho < 0.0) {
            throw new IllegalArgumentException("rho must be finite and >= 0");
        }
        if (!Double.isFinite(delta) || delta <= 0.0 || delta >= 1.0) {
            throw new IllegalArgumentException("delta must be finite and in (0, 1)");
        }
        if (rho == 0.0) {
            return 0.0;
        }
        return rho + 2.0 * Math.sqrt(rho * Math.log(1.0 / delta));
    }

    /**
     * Allocates and immediately spends {@code rhoWeight * rhoTotal} from this ledger.
     *
     * @throws IllegalArgumentException if {@code rhoWeight <= 0} or non-finite
     * @throws IllegalStateException    if cumulative {@code sum(rho_i) > rhoTotal + 1e-12}
     */
    public double allocate(double rhoWeight) {
        if (!Double.isFinite(rhoWeight) || rhoWeight <= 0.0) {
            throw new IllegalArgumentException("rhoWeight must be finite and > 0");
        }
        synchronized (lock) {
            double rho = rhoTotal * rhoWeight;
            return spendLocked("alloc#" + (queryCount + 1), rho);
        }
    }

    /**
     * Spends {@code rho} for the named query, enforcing {@code sum(rho_i) <= rhoTotal + 1e-12}.
     *
     * @throws IllegalArgumentException if {@code label} is blank or {@code rho <= 0}
     * @throws IllegalStateException    if cumulative spend would exceed {@code rhoTotal + 1e-12}
     */
    public double spend(String label, double rho) {
        synchronized (lock) {
            return spendLocked(label, rho);
        }
    }

    private double spendLocked(String label, double rho) {
        if (label == null || label.isBlank()) {
            throw new IllegalArgumentException("label must not be blank");
        }
        if (!Double.isFinite(rho) || rho <= 0.0) {
            throw new IllegalArgumentException("rho must be finite and > 0");
        }
        double next = rhoSpent + rho;
        if (next > rhoTotal + BUDGET_TOLERANCE) {
            throw new IllegalStateException(String.format(
                    Locale.ROOT,
                    "zCDP budget exceeded on query '%s': attempted %.12g + %.12g = %.12g > rhoTotal %.12g",
                    label, rhoSpent, rho, next, rhoTotal
            ));
        }
        rhoSpent = next;
        queryCount++;
        return rho;
    }

    public double rhoTotal() {
        return rhoTotal;
    }

    public double rhoSpent() {
        synchronized (lock) {
            return rhoSpent;
        }
    }

    public double remaining() {
        synchronized (lock) {
            return Math.max(0.0, rhoTotal - rhoSpent);
        }
    }

    public double delta() {
        return delta;
    }

    public int queryCount() {
        synchronized (lock) {
            return queryCount;
        }
    }

    public String mechanism() {
        return mechanism;
    }

    /** Emits an immutable snapshot receipt summarizing cumulative zCDP spend and effective epsilon. */
    public ZcdpReceipt receipt() {
        synchronized (lock) {
            double spent = Math.min(rhoSpent, rhoTotal);
            double effectiveEps = epsilonFromRhoDelta(spent, delta);
            return new ZcdpReceipt(rhoTotal, spent, delta, effectiveEps, queryCount, mechanism);
        }
    }

    /** Immutable zCDP accounting receipt embedded in {@code StatisticalProfile.PrivacyProfileEnvelope}. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ZcdpReceipt(
            double rhoTotal,
            double rhoSpent,
            double delta,
            double effectiveEpsilon,
            int queryCount,
            String mechanism
    ) {
        public ZcdpReceipt {
            if (!Double.isFinite(rhoTotal) || rhoTotal < 0.0) {
                throw new IllegalArgumentException("rhoTotal must be finite and >= 0");
            }
            if (!Double.isFinite(rhoSpent) || rhoSpent < 0.0) {
                throw new IllegalArgumentException("rhoSpent must be finite and >= 0");
            }
            if (!Double.isFinite(delta) || delta <= 0.0 || delta >= 1.0) {
                throw new IllegalArgumentException("delta must be in (0, 1)");
            }
            if (!Double.isFinite(effectiveEpsilon) || effectiveEpsilon < 0.0) {
                throw new IllegalArgumentException("effectiveEpsilon must be finite and >= 0");
            }
            if (queryCount < 0) {
                throw new IllegalArgumentException("queryCount must be >= 0");
            }
            Objects.requireNonNull(mechanism = (mechanism == null || mechanism.isBlank()) ? DEFAULT_MECHANISM : mechanism);
        }
    }
}
