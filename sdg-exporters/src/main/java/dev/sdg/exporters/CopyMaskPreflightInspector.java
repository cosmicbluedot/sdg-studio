package dev.sdg.exporters;

import dev.sdg.core.config.FpeColumnConfig;
import dev.sdg.core.config.MaskingConfig;
import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectRegistry;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.generator.DataMasker;
import dev.sdg.core.planner.CompositeKey;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.security.SqlSafetyGuard;

import java.sql.*;
import java.util.*;

/**
 * Performs read-only Dry-Run masked sampling, zero-PII-leak verification, planned FK DDL
 * inspection, and optional Target DB schema compatibility pre-flight checks.
 */
final class CopyMaskPreflightInspector {

    private CopyMaskPreflightInspector() {}

    static JdbcCopyAndMaskRunner.DryRunPreview inspect(
            Connection sourceConnection,
            DialectType sourceDialectType,
            Connection optionalTargetConnection,
            DialectType targetDialectType,
            List<TableDef> scopedTables,
            JdbcCopyAndMaskRunner.CopyMaskOptions opts,
            Map<String, Map<String, DataMasker.MaskStrategy>> masksByTableAndCol,
            DataMasker masker,
            int sampleRows,
            RelationalSubsetResolver.ResolvedSubset resolvedSubset
    ) throws SQLException {
        CopyMaskSqlSupport.enforceReadOnlyBestEffort(sourceConnection);
        DatabaseDialect srcDialect = DialectRegistry.get(sourceDialectType);
        DialectType effectiveTgtDialect = targetDialectType != null ? targetDialectType : sourceDialectType;
        DatabaseDialect tgtDialect = DialectRegistry.get(effectiveTgtDialect);
        int sampleLimit = Math.max(1, Math.min(sampleRows > 0 ? sampleRows : 5, 25));

        List<String> plannedFkStmts = opts.fkMode() == MaskingConfig.FkHandlingMode.DISABLE_TARGET_FKS
                ? TargetFkManager.buildDisableStatements(effectiveTgtDialect, tgtDialect, scopedTables)
                : List.of();

        List<JdbcCopyAndMaskRunner.TablePreview> previews = new ArrayList<>();
        long totalLeaks = 0;

        for (TableDef table : scopedTables) {
            List<ColumnDef> cols = table.generatableColumns();
            if (cols.isEmpty()) continue;

            Map<String, DataMasker.MaskStrategy> tableMasks = CopyMaskSqlSupport.findTableMasks(masksByTableAndCol, table);
            Map<String, FpeColumnConfig> tableFpe = CopyMaskSqlSupport.findTableFpeOptions(opts.fpeOptions(), table);
            String userWhere = SqlSafetyGuard.validateReadOnlyWhereClause(
                    CopyMaskSqlSupport.findTableWhere(opts.tableWhereClauses(), table));
            String selectSql = CopyMaskSqlSupport.buildSelectSql(srcDialect, table, cols, userWhere);
            boolean isSubsetFullCopy = resolvedSubset != null && resolvedSubset.fullCopyTables().contains(table.id());
            Set<CompositeKey> subsetKeys = (resolvedSubset != null && !isSubsetFullCopy)
                    ? resolvedSubset.selectedKeys().get(table.id())
                    : null;

            List<String> colNames = cols.stream().map(ColumnDef::name).toList();
            List<String> maskedColNames = cols.stream()
                    .map(ColumnDef::name)
                    .filter(c -> CopyMaskSqlSupport.findColMask(tableMasks, c) != null)
                    .toList();

            List<Map<String, Object>> maskedRows = new ArrayList<>();
            long[] tableLeaks = {0};

            if (subsetKeys != null) {
                List<CompositeKey> sampleKeys = subsetKeys.stream().limit(sampleLimit).toList();
                if (!sampleKeys.isEmpty()) {
                    List<ColumnDef> pkDefs = RelationalSubsetResolver.resolveColumnDefs(table, table.primaryKeyColumns());
                    String prefix = CopyMaskSqlSupport.buildSelectSql(srcDialect, table, cols, null);
                    RelationalSubsetResolver.forEachKeyBatch(
                            sourceConnection, srcDialect, table, pkDefs, sampleKeys, prefix, null, rs -> {
                                if (maskedRows.size() >= sampleLimit) return;
                                tableLeaks[0] += readAndMaskPreviewRow(rs, cols, tableMasks, tableFpe, masker, maskedRows);
                            });
                }
            } else {
                try (Statement st = sourceConnection.createStatement()) {
                    st.setQueryTimeout(30);
                    st.setMaxRows(sampleLimit);
                    try (ResultSet rs = st.executeQuery(selectSql)) {
                        while (rs.next()) {
                            tableLeaks[0] += readAndMaskPreviewRow(rs, cols, tableMasks, tableFpe, masker, maskedRows);
                        }
                    }
                }
            }
            totalLeaks += tableLeaks[0];

            boolean targetExists = true;
            List<String> targetWarnings = new ArrayList<>();
            if (optionalTargetConnection != null) {
                targetExists = checkTargetTableCompatibility(optionalTargetConnection, table, cols, targetWarnings);
            }

            previews.add(new JdbcCopyAndMaskRunner.TablePreview(
                    table.id().qualifiedName(),
                    colNames,
                    maskedColNames,
                    maskedRows,
                    maskedRows.size(),
                    tableLeaks[0],
                    targetExists,
                    targetWarnings
            ));
        }

        return new JdbcCopyAndMaskRunner.DryRunPreview(
                opts.fkMode(),
                optionalTargetConnection != null,
                totalLeaks == 0,
                plannedFkStmts,
                previews
        );
    }

    private static long readAndMaskPreviewRow(
            ResultSet rs,
            List<ColumnDef> cols,
            Map<String, DataMasker.MaskStrategy> tableMasks,
            Map<String, FpeColumnConfig> tableFpe,
            DataMasker masker,
            List<Map<String, Object>> maskedRows
    ) throws SQLException {
        long leaks = 0;
        Map<String, Object> row = new LinkedHashMap<>();
        for (int i = 0; i < cols.size(); i++) {
            ColumnDef col = cols.get(i);
            Object orig = CopyMaskSqlSupport.readColumnValue(rs, i + 1, col);
            DataMasker.MaskStrategy strategy = CopyMaskSqlSupport.findColMask(tableMasks, col.name());
            Object outVal = orig;
            if (strategy != null && orig != null) {
                FpeColumnConfig fpeCfg = DataMasker.isFpe(strategy)
                        ? CopyMaskSqlSupport.findColFpe(tableFpe, col.name())
                        : null;
                outVal = masker.maskValue(orig, col, strategy, fpeCfg);
                if (CopyMaskSqlSupport.isPiiLeak(orig, outVal, strategy)) {
                    leaks++;
                }
            }
            row.put(col.name(), outVal != null ? outVal.toString() : null);
        }
        maskedRows.add(row);
        return leaks;
    }

    private static boolean checkTargetTableCompatibility(
            Connection targetConn,
            TableDef table,
            List<ColumnDef> cols,
            List<String> warnings
    ) {
        try {
            DatabaseMetaData md = targetConn.getMetaData();
            String schema = table.id().schema();
            String name = table.id().name();
            Set<String> targetCols = new HashSet<>();
            try (ResultSet rs = md.getColumns(targetConn.getCatalog(), schema, name, "%")) {
                while (rs.next()) targetCols.add(rs.getString("COLUMN_NAME").toUpperCase(Locale.ROOT));
            }
            if (targetCols.isEmpty() && schema != null) {
                try (ResultSet rs = md.getColumns(null, schema.toUpperCase(Locale.ROOT), name.toUpperCase(Locale.ROOT), "%")) {
                    while (rs.next()) targetCols.add(rs.getString("COLUMN_NAME").toUpperCase(Locale.ROOT));
                }
            }
            if (targetCols.isEmpty()) {
                try (ResultSet rs = md.getColumns(null, schema != null ? schema.toLowerCase(Locale.ROOT) : null, name.toLowerCase(Locale.ROOT), "%")) {
                    while (rs.next()) targetCols.add(rs.getString("COLUMN_NAME").toUpperCase(Locale.ROOT));
                }
            }
            if (targetCols.isEmpty()) {
                warnings.add("Target table '" + table.id().sqlName() + "' was not found in the target database.");
                return false;
            }
            for (ColumnDef c : cols) {
                if (!targetCols.contains(c.name().toUpperCase(Locale.ROOT))) {
                    warnings.add("Column '" + c.name() + "' missing in target table '" + table.id().sqlName() + "'.");
                }
            }
            return true;
        } catch (SQLException e) {
            warnings.add("Could not inspect target metadata: " + e.getMessage());
            return true;
        }
    }
}
