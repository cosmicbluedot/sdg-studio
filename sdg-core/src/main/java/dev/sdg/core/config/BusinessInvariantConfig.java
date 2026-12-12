package dev.sdg.core.config;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * Project-level declarative business invariant verified across generated rows and parent-child
 * relationships during generation and reported inside {@link dev.sdg.core.generator.QualityReport}.
 * <p>
 * Any invariant failure flips {@code allAssertionsPassed} to {@code false} and causes
 * {@code sdg-cli generate} to exit non-zero in CI/CD pipelines.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class BusinessInvariantConfig {

    public enum InvariantType {
        /** Row-level SpEL boolean predicate over {@code #row} (optionally filtered by {@code when}). */
        ROW_PREDICATE,
        /** Parent-to-child count bounds for parents matching {@code when} (e.g. ENTERPRISE &rArr; >= 3 seats). */
        PARENT_CHILD_CARDINALITY,
        /** Verifies child sequence per parent: first/last step predicates and monotonic date ordering. */
        LIFECYCLE_ORDER,
        /** Verifies sibling numeric sum per parent matches {@code expectedTotal} or {@code expectedTotalExpression}. */
        SIBLING_SUM,
        /** Verifies unique tuple across {@code columns} (optionally filtered by {@code when}). */
        LOGICAL_UNIQUE,
        /** Verifies XOR mutual exclusivity across {@code columns} (exactly 1 if required, else at most 1). */
        EXCLUSIVE_GROUP
    }

    private String name;
    private InvariantType type = InvariantType.ROW_PREDICATE;
    private String table;
    private String childTable;
    private List<String> fkColumns = new ArrayList<>();
    private String when;
    private String expression;
    private Integer minCount;
    private Integer maxCount;
    private String orderByColumn;
    private String firstMatchExpression;
    private String lastMatchExpression;
    private String monotonicDateColumn;
    private String sumColumn;
    private BigDecimal expectedTotal;
    private String expectedTotalExpression;
    private BigDecimal tolerance;
    private List<String> columns = new ArrayList<>();
    private Boolean required;

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public InvariantType getType() { return type == null ? InvariantType.ROW_PREDICATE : type; }
    public void setType(InvariantType type) { this.type = type; }
    public String getTable() { return table; }
    public void setTable(String table) { this.table = table; }
    public String getChildTable() { return childTable; }
    public void setChildTable(String childTable) { this.childTable = childTable; }
    public List<String> getFkColumns() { return fkColumns == null ? List.of() : fkColumns; }
    public void setFkColumns(List<String> fkColumns) { this.fkColumns = fkColumns == null ? new ArrayList<>() : fkColumns; }
    public String getWhen() { return when; }
    public void setWhen(String when) { this.when = when; }
    public String getExpression() { return expression; }
    public void setExpression(String expression) { this.expression = expression; }
    public Integer getMinCount() { return minCount; }
    public void setMinCount(Integer minCount) { this.minCount = minCount; }
    public Integer getMaxCount() { return maxCount; }
    public void setMaxCount(Integer maxCount) { this.maxCount = maxCount; }
    public String getOrderByColumn() { return orderByColumn; }
    public void setOrderByColumn(String orderByColumn) { this.orderByColumn = orderByColumn; }
    public String getFirstMatchExpression() { return firstMatchExpression; }
    public void setFirstMatchExpression(String firstMatchExpression) { this.firstMatchExpression = firstMatchExpression; }
    public String getLastMatchExpression() { return lastMatchExpression; }
    public void setLastMatchExpression(String lastMatchExpression) { this.lastMatchExpression = lastMatchExpression; }
    public String getMonotonicDateColumn() { return monotonicDateColumn; }
    public void setMonotonicDateColumn(String monotonicDateColumn) { this.monotonicDateColumn = monotonicDateColumn; }
    public String getSumColumn() { return sumColumn; }
    public void setSumColumn(String sumColumn) { this.sumColumn = sumColumn; }
    public BigDecimal getExpectedTotal() { return expectedTotal; }
    public void setExpectedTotal(BigDecimal expectedTotal) { this.expectedTotal = expectedTotal; }
    public String getExpectedTotalExpression() { return expectedTotalExpression; }
    public void setExpectedTotalExpression(String expectedTotalExpression) { this.expectedTotalExpression = expectedTotalExpression; }
    public BigDecimal getTolerance() { return tolerance; }
    public void setTolerance(BigDecimal tolerance) { this.tolerance = tolerance; }
    public List<String> getColumns() { return columns == null ? List.of() : columns; }
    public void setColumns(List<String> columns) { this.columns = columns == null ? new ArrayList<>() : columns; }
    public Boolean getRequired() { return required; }
    public void setRequired(Boolean required) { this.required = required; }
}
