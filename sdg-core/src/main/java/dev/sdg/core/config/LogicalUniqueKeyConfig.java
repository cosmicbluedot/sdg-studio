package dev.sdg.core.config;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.List;

/**
 * Logical or filtered unique key enforced during generation even when no physical SQL UNIQUE
 * constraint or partial unique index exists in the DDL.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class LogicalUniqueKeyConfig {

    private String name;
    private List<String> columns = new ArrayList<>();
    private String where;

    public LogicalUniqueKeyConfig() {}

    public static LogicalUniqueKeyConfig of(String name, List<String> columns, String where) {
        LogicalUniqueKeyConfig cfg = new LogicalUniqueKeyConfig();
        cfg.setName(name);
        cfg.setColumns(columns);
        cfg.setWhere(where);
        return cfg;
    }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public List<String> getColumns() { return columns == null ? List.of() : columns; }
    public void setColumns(List<String> columns) { this.columns = columns == null ? new ArrayList<>() : new ArrayList<>(columns); }
    public String getWhere() { return where; }
    public void setWhere(String where) { this.where = where; }
}
