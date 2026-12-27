package dev.sdg.exporters.copymask;

import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectType;
import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.TableDef;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Generates dialect-accurate idempotent {@code UPSERT} ({@code ON CONFLICT} / {@code ON DUPLICATE KEY}
 * / {@code MERGE INTO}) SQL statements across all 6 database dialects + Generic (H2), including
 * safe no-op handling for all-PK junction tables with zero non-PK columns.
 */
public final class JdbcUpsertSupport {

    private JdbcUpsertSupport() {}

    public static String buildUpsertSql(
            DatabaseDialect dialect,
            TableDef table,
            List<ColumnDef> insertCols
    ) {
        if (table.primaryKeyColumns().isEmpty()) {
            throw new IllegalArgumentException(
                    "Table " + table.id().qualifiedName() + " requires a PRIMARY KEY for idempotent upsert.");
        }
        Set<String> pkUpper = new LinkedHashSet<>();
        for (String pk : table.primaryKeyColumns()) {
            pkUpper.add(pk.toUpperCase(Locale.ROOT));
        }

        List<ColumnDef> pkCols = new ArrayList<>();
        List<ColumnDef> nonPkCols = new ArrayList<>();
        for (ColumnDef col : insertCols) {
            if (pkUpper.contains(col.name().toUpperCase(Locale.ROOT))) {
                pkCols.add(col);
            } else {
                nonPkCols.add(col);
            }
        }
        if (pkCols.size() != pkUpper.size()) {
            throw new IllegalArgumentException(
                    "Insert columns for " + table.id().qualifiedName() + " must include all primary key columns for upsert.");
        }

        String fq = dialect.formatTableName(table.id());
        String allColList = joinQuoted(dialect, insertCols);
        String pkColList = joinQuoted(dialect, pkCols);
        String placeholders = joinPlaceholders(insertCols.size());

        return switch (dialect.type()) {
            case POSTGRESQL -> buildPostgresUpsert(dialect, fq, allColList, pkColList, placeholders, nonPkCols);
            case MYSQL -> buildMysqlUpsert(dialect, fq, allColList, placeholders, nonPkCols);
            case SQL_SERVER -> buildSqlServerMerge(dialect, fq, allColList, insertCols, pkCols, nonPkCols);
            case ORACLE -> buildSelectDualMerge(dialect, fq, allColList, insertCols, pkCols, nonPkCols, "FROM DUAL", false);
            case DB2_LUW, DB2_ZOS -> buildSelectDualMerge(dialect, fq, allColList, insertCols, pkCols, nonPkCols, "FROM SYSIBM.SYSDUMMY1", true);
            case GENERIC -> "MERGE INTO " + fq + " (" + allColList + ") KEY (" + pkColList + ") VALUES (" + placeholders + ")";
        };
    }

    private static String buildPostgresUpsert(
            DatabaseDialect dialect,
            String fq,
            String allColList,
            String pkColList,
            String placeholders,
            List<ColumnDef> nonPkCols
    ) {
        StringBuilder sb = new StringBuilder("INSERT INTO ").append(fq)
                .append(" (").append(allColList).append(") VALUES (").append(placeholders).append(") ON CONFLICT (")
                .append(pkColList).append(')');
        if (nonPkCols.isEmpty()) {
            sb.append(" DO NOTHING");
        } else {
            sb.append(" DO UPDATE SET ");
            for (int i = 0; i < nonPkCols.size(); i++) {
                if (i > 0) sb.append(", ");
                String q = dialect.quoteIdentifier(nonPkCols.get(i).name());
                sb.append(q).append(" = EXCLUDED.").append(q);
            }
        }
        return sb.toString();
    }

    private static String buildMysqlUpsert(
            DatabaseDialect dialect,
            String fq,
            String allColList,
            String placeholders,
            List<ColumnDef> nonPkCols
    ) {
        if (nonPkCols.isEmpty()) {
            return "INSERT IGNORE INTO " + fq + " (" + allColList + ") VALUES (" + placeholders + ")";
        }
        StringBuilder sb = new StringBuilder("INSERT INTO ").append(fq)
                .append(" (").append(allColList).append(") VALUES (").append(placeholders).append(") ON DUPLICATE KEY UPDATE ");
        for (int i = 0; i < nonPkCols.size(); i++) {
            if (i > 0) sb.append(", ");
            String q = dialect.quoteIdentifier(nonPkCols.get(i).name());
            sb.append(q).append(" = VALUES(").append(q).append(')');
        }
        return sb.toString();
    }

    private static String buildSqlServerMerge(
            DatabaseDialect dialect,
            String fq,
            String allColList,
            List<ColumnDef> insertCols,
            List<ColumnDef> pkCols,
            List<ColumnDef> nonPkCols
    ) {
        StringBuilder sb = new StringBuilder("MERGE INTO ").append(fq)
                .append(" AS tgt USING (VALUES (").append(joinPlaceholders(insertCols.size()))
                .append(")) AS src (").append(allColList).append(") ON (");
        appendJoinMatch(sb, dialect, pkCols);
        sb.append(')');
        if (!nonPkCols.isEmpty()) {
            sb.append(" WHEN MATCHED THEN UPDATE SET ");
            appendUpdateSet(sb, dialect, nonPkCols);
        }
        sb.append(" WHEN NOT MATCHED THEN INSERT (").append(allColList).append(") VALUES (");
        appendSrcValues(sb, dialect, insertCols);
        sb.append(");");
        return sb.toString();
    }

    private static String buildSelectDualMerge(
            DatabaseDialect dialect,
            String fq,
            String allColList,
            List<ColumnDef> insertCols,
            List<ColumnDef> pkCols,
            List<ColumnDef> nonPkCols,
            String fromClause,
            boolean asKeyword
    ) {
        String asTok = asKeyword ? " AS " : " ";
        StringBuilder sb = new StringBuilder("MERGE INTO ").append(fq).append(asTok).append("tgt USING (SELECT ");
        for (int i = 0; i < insertCols.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append("?").append(asTok).append(dialect.quoteIdentifier(insertCols.get(i).name()));
        }
        sb.append(' ').append(fromClause).append(')').append(asTok).append("src ON (");
        appendJoinMatch(sb, dialect, pkCols);
        sb.append(')');
        if (!nonPkCols.isEmpty()) {
            sb.append(" WHEN MATCHED THEN UPDATE SET ");
            appendUpdateSet(sb, dialect, nonPkCols);
        }
        sb.append(" WHEN NOT MATCHED THEN INSERT (").append(allColList).append(") VALUES (");
        appendSrcValues(sb, dialect, insertCols);
        sb.append(')');
        return sb.toString();
    }

    private static void appendJoinMatch(StringBuilder sb, DatabaseDialect dialect, List<ColumnDef> pkCols) {
        for (int i = 0; i < pkCols.size(); i++) {
            if (i > 0) sb.append(" AND ");
            String q = dialect.quoteIdentifier(pkCols.get(i).name());
            sb.append("tgt.").append(q).append(" = src.").append(q);
        }
    }

    private static void appendUpdateSet(StringBuilder sb, DatabaseDialect dialect, List<ColumnDef> nonPkCols) {
        for (int i = 0; i < nonPkCols.size(); i++) {
            if (i > 0) sb.append(", ");
            String q = dialect.quoteIdentifier(nonPkCols.get(i).name());
            sb.append("tgt.").append(q).append(" = src.").append(q);
        }
    }

    private static void appendSrcValues(StringBuilder sb, DatabaseDialect dialect, List<ColumnDef> cols) {
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append("src.").append(dialect.quoteIdentifier(cols.get(i).name()));
        }
    }

    private static String joinQuoted(DatabaseDialect dialect, List<ColumnDef> cols) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cols.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(dialect.quoteIdentifier(cols.get(i).name()));
        }
        return sb.toString();
    }

    private static String joinPlaceholders(int count) {
        StringBuilder sb = new StringBuilder(count * 3);
        for (int i = 0; i < count; i++) {
            if (i > 0) sb.append(", ");
            sb.append('?');
        }
        return sb.toString();
    }
}
