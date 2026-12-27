package dev.sdg.core.parser;

import dev.sdg.core.dialect.DatabaseDialect;
import dev.sdg.core.dialect.DialectId;
import dev.sdg.core.schema.*;
import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.Statements;
import net.sf.jsqlparser.statement.alter.Alter;
import net.sf.jsqlparser.statement.alter.AlterExpression;
import net.sf.jsqlparser.statement.alter.AlterOperation;
import net.sf.jsqlparser.statement.create.table.ColDataType;
import net.sf.jsqlparser.statement.drop.Drop;

import java.util.*;

/**
 * Shared mutable schema accumulator supporting sequential DDL/migration evolution
 * ({@code CREATE TABLE}, {@code ALTER TABLE ADD/DROP}, {@code DROP TABLE}) across
 * {@link FlywayMigrationSchemaParser} and {@link LiquibaseChangelogSchemaParser}.
 */
final class SchemaMutationState {

    private final DatabaseDialect dialect;
    private final DialectId dialectId;
    private final DdlSchemaParser ddlParser = new DdlSchemaParser();
    private final Map<TableId, MutableTable> tables = new LinkedHashMap<>();

    SchemaMutationState(DialectId dialectId, DatabaseDialect dialect) {
        this.dialectId = dialectId;
        this.dialect = dialect;
    }

    void applySql(String rawSql) {
        if (rawSql == null || rawSql.isBlank()) return;
        SchemaModel parsed = ddlParser.parse(rawSql, dialectId);
        for (TableDef td : parsed.allTables()) {
            tables.put(td.id(), MutableTable.from(td));
        }

        String normalized = dialect.preprocessDdl(DdlComplexTypeScanner.scanAndNormalize(rawSql, dialect).normalizedDdl());
        try {
            Statements stmts = CCJSqlParserUtil.parseStatements(normalized);
            for (Statement stmt : stmts) {
                if (stmt instanceof Alter alter) {
                    applyAlterColumns(alter);
                } else if (stmt instanceof Drop drop && "TABLE".equalsIgnoreCase(drop.getType())) {
                    TableId id = toTableId(drop.getName());
                    tables.remove(id);
                }
            }
        } catch (JSQLParserException ignored) {
            // Best-effort fallback: DdlSchemaParser already logged/parsed valid statements
        }
    }

    private void applyAlterColumns(Alter alter) {
        TableId tableId = toTableId(alter.getTable());
        MutableTable mt = findTable(tableId);
        if (mt == null || alter.getAlterExpressions() == null) return;
        for (AlterExpression expr : alter.getAlterExpressions()) {
            if (expr.getOperation() == AlterOperation.DROP && expr.getColumnName() != null) {
                dropColumn(tableId, DdlSchemaParser.cleanIdentifier(expr.getColumnName()));
            } else if (expr.getOperation() == AlterOperation.ADD && expr.getColDataTypeList() != null) {
                for (AlterExpression.ColumnDataType cdt : expr.getColDataTypeList()) {
                    String colName = DdlSchemaParser.cleanIdentifier(cdt.getColumnName());
                    ColDataType dt = cdt.getColDataType();
                    String rawType = dt != null ? dt.getDataType() : "VARCHAR";
                    List<String> specs = cdt.getColumnSpecs() != null ? cdt.getColumnSpecs() : List.of();
                    boolean nullable = !String.join(" ", specs).toUpperCase(Locale.ROOT).contains("NOT NULL");
                    ColumnTypeSpec spec = DdlComplexTypeScanner.parseTypeSpec(dt != null ? dt.toString() : rawType, dialect);
                    LogicalType lt = spec.kind() == ColumnTypeSpec.Kind.ARRAY ? LogicalType.ARRAY
                            : spec.kind() == ColumnTypeSpec.Kind.STRUCT ? LogicalType.STRUCT
                            : spec.kind() == ColumnTypeSpec.Kind.VECTOR ? LogicalType.VECTOR
                            : dialect.mapSqlType(rawType);
                    mt.addOrReplaceColumn(new ColumnDef(
                            colName, rawType, lt, null, null, null,
                            nullable, null, false, false, false, spec
                    ));
                }
            }
        }
    }

    MutableTable getOrCreateTable(TableId id) {
        MutableTable existing = findTable(id);
        if (existing != null) return existing;
        MutableTable created = new MutableTable(id);
        tables.put(id, created);
        return created;
    }

    MutableTable findTable(TableId id) {
        if (id == null) return null;
        MutableTable exact = tables.get(id);
        if (exact != null) return exact;
        for (MutableTable mt : tables.values()) {
            if (mt.id.name().equalsIgnoreCase(id.name())
                    && (id.schema() == null || mt.id.schema() == null || id.schema().equalsIgnoreCase(mt.id.schema()))) {
                return mt;
            }
        }
        return null;
    }

    void dropTable(TableId id) {
        MutableTable mt = findTable(id);
        if (mt != null) {
            tables.remove(mt.id);
        }
    }

    void dropColumn(TableId tableId, String colName) {
        MutableTable mt = findTable(tableId);
        if (mt == null || colName == null) return;
        mt.columns.removeIf(c -> c.name().equalsIgnoreCase(colName));
        mt.primaryKeyColumns.removeIf(c -> c.equalsIgnoreCase(colName));
    }

    SchemaModel toSchemaModel() {
        List<TableDef> out = new ArrayList<>(tables.size());
        for (MutableTable mt : tables.values()) {
            out.add(mt.toTableDef());
        }
        return new SchemaModel(dialectId, out);
    }

    private TableId toTableId(net.sf.jsqlparser.schema.Table tbl) {
        String schema = tbl.getSchemaName();
        if (schema == null || schema.isBlank()) {
            schema = dialect.defaultSchema();
        }
        return TableId.of(schema, DdlSchemaParser.cleanIdentifier(tbl.getName()));
    }

    static final class MutableTable {
        final TableId id;
        final List<ColumnDef> columns = new ArrayList<>();
        final List<String> primaryKeyColumns = new ArrayList<>();
        final List<UniqueConstraintDef> uniqueConstraints = new ArrayList<>();
        final List<ForeignKeyDef> foreignKeys = new ArrayList<>();
        final List<CheckConstraintDef> checkConstraints = new ArrayList<>();
        final List<ExclusionConstraintDef> exclusionConstraints = new ArrayList<>();

        MutableTable(TableId id) { this.id = id; }

        static MutableTable from(TableDef td) {
            MutableTable mt = new MutableTable(td.id());
            mt.columns.addAll(td.columns());
            mt.primaryKeyColumns.addAll(td.primaryKeyColumns());
            for (UniqueConstraintDef uk : td.uniqueConstraints()) {
                if (!uk.primaryKey()) mt.uniqueConstraints.add(uk);
            }
            mt.foreignKeys.addAll(td.foreignKeys());
            mt.checkConstraints.addAll(td.checkConstraints());
            mt.exclusionConstraints.addAll(td.exclusionConstraints());
            return mt;
        }

        void addOrReplaceColumn(ColumnDef col) {
            for (int i = 0; i < columns.size(); i++) {
                if (columns.get(i).name().equalsIgnoreCase(col.name())) {
                    columns.set(i, col);
                    return;
                }
            }
            columns.add(col);
        }

        void markNotNull(List<String> colNames) {
            Set<String> targets = new HashSet<>();
            colNames.forEach(c -> targets.add(c.toUpperCase(Locale.ROOT)));
            for (int i = 0; i < columns.size(); i++) {
                ColumnDef c = columns.get(i);
                if (targets.contains(c.name().toUpperCase(Locale.ROOT)) && c.nullable()) {
                    columns.set(i, new ColumnDef(
                            c.name(), c.rawSqlType(), c.logicalType(), c.length(), c.precision(), c.scale(),
                            false, c.defaultExpression(), c.identity(), c.computed(), c.temporal(), c.typeSpec()));
                }
            }
        }

        TableDef toTableDef() {
            List<UniqueConstraintDef> allUnique = new ArrayList<>(uniqueConstraints);
            if (!primaryKeyColumns.isEmpty()) {
                allUnique.addFirst(new UniqueConstraintDef("PK_" + id.name(), primaryKeyColumns, true));
            }
            return new TableDef(id, columns, primaryKeyColumns, allUnique, foreignKeys, checkConstraints, exclusionConstraints);
        }
    }
}
