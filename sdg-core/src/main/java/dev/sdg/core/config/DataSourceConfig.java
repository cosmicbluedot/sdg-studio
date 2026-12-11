package dev.sdg.core.config;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.sdg.core.dialect.DialectType;

import java.util.ArrayList;
import java.util.List;

/**
 * Configuration for a named data source within a multi-datasource project (e.g. a DB2 z/OS
 * mainframe source and a SQL Server downstream database mapped together in the same project).
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class DataSourceConfig {

    private String id;
    private String name;
    private DialectType dialect = DialectType.GENERIC;
    private List<String> ddlFiles = new ArrayList<>();
    private String jdbcUrl;
    private List<String> schemas = new ArrayList<>();
    private List<String> includeTables = new ArrayList<>();

    public DataSourceConfig() {}

    public DataSourceConfig(String id, String name, DialectType dialect) {
        this.id = id;
        this.name = name;
        this.dialect = dialect;
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getName() { return name != null && !name.isBlank() ? name : id; }
    public void setName(String name) { this.name = name; }
    public DialectType getDialect() { return dialect == null ? DialectType.GENERIC : dialect; }
    public void setDialect(DialectType dialect) { this.dialect = dialect; }
    public List<String> getDdlFiles() { return ddlFiles; }
    public void setDdlFiles(List<String> ddlFiles) { this.ddlFiles = ddlFiles; }
    public String getJdbcUrl() { return jdbcUrl; }
    public void setJdbcUrl(String jdbcUrl) { this.jdbcUrl = jdbcUrl; }
    public List<String> getSchemas() { return schemas; }
    public void setSchemas(List<String> schemas) { this.schemas = schemas; }
    public List<String> getIncludeTables() { return includeTables; }
    public void setIncludeTables(List<String> includeTables) { this.includeTables = includeTables; }
}
