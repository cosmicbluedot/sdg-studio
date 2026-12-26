package dev.sdg.core.config;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * Constructive running-balance ledger accumulator ({@code stateAccumulators}) guaranteeing
 * {@code balance_after == balance_before + delta} and {@code minBalance <= balance <= maxBalance}
 * per parent or partition key with exact integer minor-unit arithmetic.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class LedgerAccumulatorConfig {

    private String name;
    private String parentTable;
    private List<String> partitionColumns = new ArrayList<>();
    private String deltaColumn;
    private String balanceBeforeColumn;
    private String balanceAfterColumn;
    private BigDecimal initialBalance = BigDecimal.ZERO;
    private String initialBalanceExpression;
    private BigDecimal minBalance = BigDecimal.ZERO;
    private String minBalanceExpression;
    private BigDecimal maxBalance;
    private String maxBalanceExpression;
    private Integer scale;
    private BigDecimal deltaMin;
    private BigDecimal deltaMax;

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getParentTable() { return parentTable; }
    public void setParentTable(String parentTable) { this.parentTable = parentTable; }

    public List<String> getPartitionColumns() {
        return partitionColumns == null ? List.of() : partitionColumns;
    }

    public void setPartitionColumns(List<String> partitionColumns) {
        this.partitionColumns = partitionColumns == null ? new ArrayList<>() : new ArrayList<>(partitionColumns);
    }

    public String getDeltaColumn() { return deltaColumn; }
    public void setDeltaColumn(String deltaColumn) { this.deltaColumn = deltaColumn; }

    public String getBalanceBeforeColumn() { return balanceBeforeColumn; }
    public void setBalanceBeforeColumn(String balanceBeforeColumn) { this.balanceBeforeColumn = balanceBeforeColumn; }

    public String getBalanceAfterColumn() { return balanceAfterColumn; }
    public void setBalanceAfterColumn(String balanceAfterColumn) { this.balanceAfterColumn = balanceAfterColumn; }

    public BigDecimal getInitialBalance() { return initialBalance; }
    public void setInitialBalance(BigDecimal initialBalance) { this.initialBalance = initialBalance; }

    public String getInitialBalanceExpression() { return initialBalanceExpression; }
    public void setInitialBalanceExpression(String initialBalanceExpression) { this.initialBalanceExpression = initialBalanceExpression; }

    public BigDecimal getMinBalance() { return minBalance; }
    public void setMinBalance(BigDecimal minBalance) { this.minBalance = minBalance; }

    public String getMinBalanceExpression() { return minBalanceExpression; }
    public void setMinBalanceExpression(String minBalanceExpression) { this.minBalanceExpression = minBalanceExpression; }

    public BigDecimal getMaxBalance() { return maxBalance; }
    public void setMaxBalance(BigDecimal maxBalance) { this.maxBalance = maxBalance; }

    public String getMaxBalanceExpression() { return maxBalanceExpression; }
    public void setMaxBalanceExpression(String maxBalanceExpression) { this.maxBalanceExpression = maxBalanceExpression; }

    public Integer getScale() { return scale; }
    public void setScale(Integer scale) { this.scale = scale; }

    public BigDecimal getDeltaMin() { return deltaMin; }
    public void setDeltaMin(BigDecimal deltaMin) { this.deltaMin = deltaMin; }

    public BigDecimal getDeltaMax() { return deltaMax; }
    public void setDeltaMax(BigDecimal deltaMax) { this.deltaMax = deltaMax; }
}
