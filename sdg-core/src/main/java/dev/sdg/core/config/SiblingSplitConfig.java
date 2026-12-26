package dev.sdg.core.config;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;

/**
 * Exact sibling allocation / sum-to-target split across all child rows sharing a parent.
 * <p>
 * Supports two generic modes:
 * <ul>
 *   <li>{@code PARTITION} (default): partitions a constant {@code targetTotal} (e.g. {@code 100.00})
 *       or parent expression {@code targetTotalExpression} (e.g. {@code #parent['total_amount']})
 *       across sibling rows so the sum matches to the exact smallest decimal unit with zero rounding drift.</li>
 *   <li>{@code BALANCED_PAIRS}: double-entry ledger balance where sibling rows split into debit and credit
 *       entries whose sums match exactly ({@code SUM(debits) == SUM(credits)}), optionally setting
 *       {@code debitCreditColumn} to {@code debitValue} / {@code creditValue} (or signed positive/negative values).</li>
 * </ul>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class SiblingSplitConfig {

    private String name;
    private String parentTable;
    private String column;
    private BigDecimal targetTotal;
    private String targetTotalExpression;
    private Integer scale;
    private BigDecimal minShare;
    private String mode = "PARTITION"; // PARTITION, BALANCED_PAIRS, or FX_BALANCED_PAIRS
    private String when;
    private String debitCreditColumn;
    private String debitValue = "DEBIT";
    private String creditValue = "CREDIT";
    private String foreignAmountColumn;
    private String fxRateColumn;
    private String currencyColumn;
    private String baseCurrency = "USD";

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getParentTable() { return parentTable; }
    public void setParentTable(String parentTable) { this.parentTable = parentTable; }
    public String getColumn() { return column; }
    public void setColumn(String column) { this.column = column; }
    public BigDecimal getTargetTotal() { return targetTotal; }
    public void setTargetTotal(BigDecimal targetTotal) { this.targetTotal = targetTotal; }
    public String getTargetTotalExpression() { return targetTotalExpression; }
    public void setTargetTotalExpression(String targetTotalExpression) { this.targetTotalExpression = targetTotalExpression; }
    public Integer getScale() { return scale; }
    public void setScale(Integer scale) { this.scale = scale; }
    public BigDecimal getMinShare() { return minShare; }
    public void setMinShare(BigDecimal minShare) { this.minShare = minShare; }
    public String getMode() { return mode == null || mode.isBlank() ? "PARTITION" : mode; }
    public void setMode(String mode) { this.mode = mode; }
    public String getWhen() { return when; }
    public void setWhen(String when) { this.when = when; }
    public String getDebitCreditColumn() { return debitCreditColumn; }
    public void setDebitCreditColumn(String debitCreditColumn) { this.debitCreditColumn = debitCreditColumn; }
    public String getDebitValue() { return debitValue == null || debitValue.isBlank() ? "DEBIT" : debitValue; }
    public void setDebitValue(String debitValue) { this.debitValue = debitValue; }
    public String getCreditValue() { return creditValue == null || creditValue.isBlank() ? "CREDIT" : creditValue; }
    public void setCreditValue(String creditValue) { this.creditValue = creditValue; }
    public String getForeignAmountColumn() { return foreignAmountColumn; }
    public void setForeignAmountColumn(String foreignAmountColumn) { this.foreignAmountColumn = foreignAmountColumn; }
    public String getFxRateColumn() { return fxRateColumn; }
    public void setFxRateColumn(String fxRateColumn) { this.fxRateColumn = fxRateColumn; }
    public String getCurrencyColumn() { return currencyColumn; }
    public void setCurrencyColumn(String currencyColumn) { this.currencyColumn = currencyColumn; }
    public String getBaseCurrency() { return baseCurrency == null || baseCurrency.isBlank() ? "USD" : baseCurrency; }
    public void setBaseCurrency(String baseCurrency) { this.baseCurrency = baseCurrency; }
}
