package dev.sdg.core.config;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Unified same-table and cross-table statistical correlation group ("Linked Columns") backed by
 * a {@link dev.sdg.core.stats.ConditionalGaussianCopula}.
 * <p>
 * Preserves each column's own individual curve (Normal, Log-Normal, Empirical, Seasonal, Uniform)
 * while coupling their percentile ranks via {@link #correlations}. Parent columns use the same
 * path syntax as {@link dev.sdg.core.generator.ParentContext}: {@code parent.<col>} for the
 * driving parent or {@code fk.<fkColOrTable>.<col>} for multi-parent diamond FKs.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class LinkedColumnsConfig {

    private String name;
    /** Local columns on this table whose values are sampled jointly. */
    private List<String> columns = new ArrayList<>();
    /** Optional already-generated parent conditioning columns ({@code parent.<col>} or {@code fk.<fk>.<col>}). */
    private List<String> parentColumns = new ArrayList<>();
    /** Pairwise latent Gaussian correlations ({@code r} in {@code [-1.0, 1.0]}). Unspecified pairs default to {@code 0.0}. */
    private List<CorrelationPair> correlations = new ArrayList<>();
    /** Optional sibling-to-sibling consistency (intraclass correlation in {@code [0.0, 0.99]}). */
    private Double withinParentConsistency;
    /** Optional Student-<em>t</em> degrees of freedom (&gt; 2.0) enabling heavy joint tail dependence (null = Gaussian). */
    private Double tailDegreesOfFreedom;
    /** When {@code true}, non-PSD correlation matrices emit a WARNING and auto-project to the nearest valid matrix. */
    private Boolean autoRepairMatrix;
    /** Optional same-group monotonic inequality constraints ({@code lowerColumn <= upperColumn} or {@code <}). */
    private List<OrderConstraint> orderConstraints = new ArrayList<>();

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class OrderConstraint {
        private String lowerColumn;
        private String upperColumn;
        private boolean strict;

        public OrderConstraint() {}

        public OrderConstraint(String lowerColumn, String upperColumn, boolean strict) {
            this.lowerColumn = lowerColumn;
            this.upperColumn = upperColumn;
            this.strict = strict;
        }

        public String getLowerColumn() { return lowerColumn; }
        public void setLowerColumn(String lowerColumn) { this.lowerColumn = lowerColumn; }
        public String getUpperColumn() { return upperColumn; }
        public void setUpperColumn(String upperColumn) { this.upperColumn = upperColumn; }
        public boolean isStrict() { return strict; }
        public void setStrict(boolean strict) { this.strict = strict; }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class CorrelationPair {
        private String columnA;
        private String columnB;
        private double r;

        public CorrelationPair() {}

        public CorrelationPair(String columnA, String columnB, double r) {
            this.columnA = columnA;
            this.columnB = columnB;
            this.r = r;
        }

        public String getColumnA() { return columnA; }
        public void setColumnA(String columnA) { this.columnA = columnA; }
        public String getColumnB() { return columnB; }
        public void setColumnB(String columnB) { this.columnB = columnB; }
        public double getR() { return r; }
        public void setR(double r) { this.r = r; }
    }

    public static boolean isParentRef(String ref) {
        if (ref == null) return false;
        String lower = ref.trim().toLowerCase(Locale.ROOT);
        return lower.startsWith("parent.") || lower.startsWith("fk.");
    }

    /** Returns all declared parent column references (deduplicated, including any referenced directly inside {@link #correlations}). */
    public List<String> effectiveParentColumns() {
        Set<String> seen = new LinkedHashSet<>();
        List<String> out = new ArrayList<>();
        if (parentColumns != null) {
            for (String p : parentColumns) {
                if (p != null && !p.isBlank() && seen.add(p.trim().toLowerCase(Locale.ROOT))) {
                    out.add(p.trim());
                }
            }
        }
        if (correlations != null) {
            for (CorrelationPair pair : correlations) {
                if (pair == null) continue;
                if (isParentRef(pair.getColumnA()) && seen.add(pair.getColumnA().trim().toLowerCase(Locale.ROOT))) {
                    out.add(pair.getColumnA().trim());
                }
                if (isParentRef(pair.getColumnB()) && seen.add(pair.getColumnB().trim().toLowerCase(Locale.ROOT))) {
                    out.add(pair.getColumnB().trim());
                }
            }
        }
        return out;
    }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public List<String> getColumns() { return columns == null ? List.of() : columns; }
    public void setColumns(List<String> columns) {
        this.columns = columns == null ? new ArrayList<>() : new ArrayList<>(columns);
    }
    public List<String> getParentColumns() { return parentColumns == null ? List.of() : parentColumns; }
    public void setParentColumns(List<String> parentColumns) {
        this.parentColumns = parentColumns == null ? new ArrayList<>() : new ArrayList<>(parentColumns);
    }
    public List<CorrelationPair> getCorrelations() { return correlations == null ? List.of() : correlations; }
    public void setCorrelations(List<CorrelationPair> correlations) {
        this.correlations = correlations == null ? new ArrayList<>() : new ArrayList<>(correlations);
    }
    public Double getWithinParentConsistency() { return withinParentConsistency; }
    public void setWithinParentConsistency(Double withinParentConsistency) { this.withinParentConsistency = withinParentConsistency; }
    public Double getTailDegreesOfFreedom() { return tailDegreesOfFreedom; }
    public void setTailDegreesOfFreedom(Double tailDegreesOfFreedom) { this.tailDegreesOfFreedom = tailDegreesOfFreedom; }
    public Boolean getAutoRepairMatrix() { return autoRepairMatrix; }
    public void setAutoRepairMatrix(Boolean autoRepairMatrix) { this.autoRepairMatrix = autoRepairMatrix; }
    public List<OrderConstraint> getOrderConstraints() {
        return orderConstraints == null ? List.of() : orderConstraints;
    }
    public void setOrderConstraints(List<OrderConstraint> orderConstraints) {
        this.orderConstraints = orderConstraints == null ? new ArrayList<>() : new ArrayList<>(orderConstraints);
    }
}
