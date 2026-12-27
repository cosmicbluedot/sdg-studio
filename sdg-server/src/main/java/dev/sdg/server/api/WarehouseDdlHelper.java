package dev.sdg.server.api;

import dev.sdg.core.config.ProjectConfig;
import dev.sdg.core.config.TableMode;
import dev.sdg.core.planner.DependencyPlanner;
import dev.sdg.core.planner.GenerationPlan;
import dev.sdg.core.planner.TablePlan;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.exporters.WarehouseDdlGenerator;
import dev.sdg.exporters.WarehouseDdlGenerator.WarehouseOptions;
import dev.sdg.exporters.WarehouseDdlGenerator.WarehouseScriptBundle;
import dev.sdg.server.api.StudioFeaturesDtos.WarehouseDdlRequest;
import dev.sdg.server.api.StudioFeaturesDtos.WarehouseDdlResponse;

import java.util.ArrayList;
import java.util.List;

/**
 * Package-private helper generating deterministic Snowflake/BigQuery/Databricks/Redshift
 * DDL and bulk-load statements for {@link StudioFeaturesService}.
 */
final class WarehouseDdlHelper {

    private WarehouseDdlHelper() {}

    static WarehouseDdlResponse generate(
            SchemaModel schema,
            ProjectConfig cfg,
            WarehouseDdlRequest req,
            DependencyPlanner planner
    ) {
        if (req == null || req.target() == null) {
            throw new IllegalArgumentException("target warehouse is required");
        }
        if (schema == null || schema.tableCount() == 0) {
            throw new IllegalArgumentException("Project schema contains no tables for warehouse DDL generation");
        }
        List<TableDef> tables = resolveTables(schema, cfg, req, planner);
        WarehouseOptions opts = new WarehouseOptions(
                req.target(),
                req.catalog(),
                req.schema(),
                req.stage(),
                req.uriPrefix(),
                req.iamRole(),
                Boolean.TRUE.equals(req.copyIntoForDatabricks())
        );
        WarehouseScriptBundle bundle = WarehouseDdlGenerator.generate(tables, opts);
        return new WarehouseDdlResponse(
                bundle.target(),
                bundle.fileName(),
                bundle.sqlScript(),
                bundle.statementsByTable(),
                tables.size()
        );
    }

    private static List<TableDef> resolveTables(
            SchemaModel schema, ProjectConfig cfg, WarehouseDdlRequest req, DependencyPlanner planner
    ) {
        ProjectConfig planCfg = new ProjectConfig();
        planCfg.setDialectId(cfg.getDialectId());
        planCfg.setLogicalForeignKeys(cfg.getLogicalForeignKeys());
        planCfg.setTables(cfg.getTables());
        planCfg.setProjectTables(cfg.getProjectTables());

        List<String> subset = selectSubset(req.subsetTables(), cfg);
        boolean isProjectScopeDefault = (req.subsetTables() == null || req.subsetTables().isEmpty())
                && (cfg.getSubsetTables() == null || cfg.getSubsetTables().isEmpty());
        if (!subset.isEmpty() && !isProjectScopeDefault) {
            planCfg.setSubsetTables(subset);
            planCfg.setIncludeChildTables(req.includeChildTables() != null
                    ? req.includeChildTables() : cfg.isIncludeChildTables());
        }

        GenerationPlan plan = planner.plan(schema, planCfg);
        String dsFilter = (req.dataSourceId() == null || req.dataSourceId().isBlank())
                ? null : req.dataSourceId().trim();
        List<TableDef> generatable = new ArrayList<>(plan.insertOrder().size());
        List<TableDef> allInOrder = new ArrayList<>(plan.insertOrder().size());
        for (TablePlan tp : plan.insertOrder()) {
            if (dsFilter != null && !matchesDataSource(tp.table(), dsFilter)) {
                continue;
            }
            allInOrder.add(tp.table());
            if (tp.mode() != TableMode.SKIP && tp.mode() != TableMode.EXISTING_DB) {
                generatable.add(tp.table());
            }
        }
        List<TableDef> chosen = generatable.isEmpty() ? allInOrder : generatable;
        if (chosen.isEmpty()) {
            throw new IllegalArgumentException("No tables matched the requested warehouse DDL scope");
        }
        return chosen;
    }

    private static List<String> selectSubset(List<String> reqSubset, ProjectConfig cfg) {
        if (reqSubset != null && !reqSubset.isEmpty()) return List.copyOf(reqSubset);
        if (cfg.getSubsetTables() != null && !cfg.getSubsetTables().isEmpty()) return List.copyOf(cfg.getSubsetTables());
        if (cfg.getProjectTables() != null && !cfg.getProjectTables().isEmpty()) return List.copyOf(cfg.getProjectTables());
        return List.of();
    }

    private static boolean matchesDataSource(TableDef table, String dsFilter) {
        String tableDs = table.id().dataSource();
        if (tableDs == null || tableDs.isBlank()) {
            return "default".equalsIgnoreCase(dsFilter) || "primary".equalsIgnoreCase(dsFilter);
        }
        return tableDs.equalsIgnoreCase(dsFilter);
    }
}
