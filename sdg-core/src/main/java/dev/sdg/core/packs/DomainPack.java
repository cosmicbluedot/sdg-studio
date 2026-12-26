package dev.sdg.core.packs;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import dev.sdg.core.api.PublicApi;
import dev.sdg.core.config.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Composable v0.8 domain template pack bundle deserialized from {@code /packs/*.yaml}.
 */
@PublicApi
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public class DomainPack {

    private String id;
    private String name;
    private String domain;
    private String description;
    private List<String> highlights = new ArrayList<>();
    private HolidayCalendarConfig holidayCalendar;
    private Map<String, ColumnRuleConfig> templates = new LinkedHashMap<>();
    private Map<String, TableConfig> tables = new LinkedHashMap<>();
    private List<ProjectConfig.LogicalForeignKeyConfig> logicalForeignKeys = new ArrayList<>();
    private List<BusinessInvariantConfig> invariants = new ArrayList<>();
    private List<ProjectConfig.AssertionConfig> assertions = new ArrayList<>();

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getDomain() { return domain; }
    public void setDomain(String domain) { this.domain = domain; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    public List<String> getHighlights() { return highlights == null ? List.of() : highlights; }
    public void setHighlights(List<String> highlights) {
        this.highlights = highlights == null ? new ArrayList<>() : new ArrayList<>(highlights);
    }

    public HolidayCalendarConfig getHolidayCalendar() { return holidayCalendar; }
    public void setHolidayCalendar(HolidayCalendarConfig holidayCalendar) { this.holidayCalendar = holidayCalendar; }

    public Map<String, ColumnRuleConfig> getTemplates() { return templates == null ? Map.of() : templates; }
    public void setTemplates(Map<String, ColumnRuleConfig> templates) {
        this.templates = templates == null ? new LinkedHashMap<>() : new LinkedHashMap<>(templates);
    }

    public Map<String, TableConfig> getTables() { return tables == null ? Map.of() : tables; }
    public void setTables(Map<String, TableConfig> tables) {
        this.tables = tables == null ? new LinkedHashMap<>() : new LinkedHashMap<>(tables);
    }

    public List<ProjectConfig.LogicalForeignKeyConfig> getLogicalForeignKeys() {
        return logicalForeignKeys == null ? List.of() : logicalForeignKeys;
    }
    public void setLogicalForeignKeys(List<ProjectConfig.LogicalForeignKeyConfig> logicalForeignKeys) {
        this.logicalForeignKeys = logicalForeignKeys == null ? new ArrayList<>() : new ArrayList<>(logicalForeignKeys);
    }

    public List<BusinessInvariantConfig> getInvariants() { return invariants == null ? List.of() : invariants; }
    public void setInvariants(List<BusinessInvariantConfig> invariants) {
        this.invariants = invariants == null ? new ArrayList<>() : new ArrayList<>(invariants);
    }

    public List<ProjectConfig.AssertionConfig> getAssertions() { return assertions == null ? List.of() : assertions; }
    public void setAssertions(List<ProjectConfig.AssertionConfig> assertions) {
        this.assertions = assertions == null ? new ArrayList<>() : new ArrayList<>(assertions);
    }
}
