package dev.sdg.core.config;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.List;

/**
 * Tenant-scoped / diamond-consistent ("same-owner") foreign key constraint.
 * <p>
 * Example: {@code settlements} has both {@code org_id} and {@code bank_account_id}, where
 * {@code bank_accounts} also owns an {@code org_id}. Declaring a scoped FK ensures
 * {@code bank_account_id} is chosen ONLY from {@code bank_accounts} rows where
 * {@code bank_accounts.org_id == settlements.org_id}, eliminating cross-tenant FK leaks.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ScopedForeignKeyConfig {

    public enum FallbackPolicy {
        /** If the FK is nullable and no matching same-owner parent exists, emit NULL; otherwise fall back to any parent. */
        NULL_IF_NULLABLE,
        /** Fall back to any valid row in the target parent pool when no same-owner match exists. */
        ANY_PARENT,
        /** Fail generation immediately if a row cannot find a same-owner parent match. */
        ERROR
    }

    private String name;
    private List<String> fkColumns = new ArrayList<>();
    private String matchColumn;
    private String localColumn;
    private FallbackPolicy fallbackPolicy;

    public ScopedForeignKeyConfig() {}

    public static ScopedForeignKeyConfig of(String name, List<String> fkColumns, String matchColumn, String localColumn) {
        ScopedForeignKeyConfig c = new ScopedForeignKeyConfig();
        c.name = name;
        c.fkColumns = fkColumns == null ? new ArrayList<>() : new ArrayList<>(fkColumns);
        c.matchColumn = matchColumn;
        c.localColumn = localColumn;
        return c;
    }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public List<String> getFkColumns() { return fkColumns == null ? List.of() : fkColumns; }
    public void setFkColumns(List<String> fkColumns) {
        this.fkColumns = fkColumns == null ? new ArrayList<>() : new ArrayList<>(fkColumns);
    }

    public String getMatchColumn() { return matchColumn; }
    public void setMatchColumn(String matchColumn) { this.matchColumn = matchColumn; }

    public String getLocalColumn() { return localColumn; }
    public void setLocalColumn(String localColumn) { this.localColumn = localColumn; }

    public FallbackPolicy getFallbackPolicy() {
        return fallbackPolicy == null ? FallbackPolicy.NULL_IF_NULLABLE : fallbackPolicy;
    }
    public void setFallbackPolicy(FallbackPolicy fallbackPolicy) { this.fallbackPolicy = fallbackPolicy; }
}
