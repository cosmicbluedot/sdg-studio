package dev.sdg.core.view;

import dev.sdg.core.schema.ColumnDef;
import dev.sdg.core.schema.ForeignKeyDef;
import dev.sdg.core.schema.SchemaModel;
import dev.sdg.core.schema.TableDef;
import dev.sdg.core.view.ViewPredicateExtractor.ColumnRef;
import dev.sdg.core.view.ViewSynthesisModels.ViewJoinEdge;
import dev.sdg.core.view.ViewSynthesisModels.ViewJoinKind;
import dev.sdg.core.view.ViewSynthesisModels.ViewPredicate;
import dev.sdg.core.view.ViewSynthesisModels.ViewProjection;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.select.FromItem;
import net.sf.jsqlparser.statement.select.ParenthesedSelect;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * Lexical table, alias, and CTE resolution scope for a single {@link PlainSelect} block inside
 * {@link SqlViewAnalyzer}.
 */
final class ViewQueryScope implements ViewPredicateExtractor.ScopeResolver {

    record CteColumn(String outputAlias, ColumnRef target) {}

    record CteInfo(
            String name,
            List<String> referencedTables,
            List<String> unmappedTables,
            List<ViewJoinEdge> joins,
            List<ViewPredicate> predicates,
            List<String> groupByColumns,
            List<String> warnings,
            Map<String, CteColumn> columnMap,
            TableDef primaryTable
    ) {}

    record QueryResult(
            Set<String> referencedTables,
            Set<String> unmappedTables,
            List<ViewJoinEdge> joins,
            List<ViewProjection> projections,
            List<ViewPredicate> predicates,
            List<String> groupByColumns,
            List<String> warnings
    ) {}

    final SchemaModel schema;
    final Map<String, CteInfo> cteMap;
    final Function<PlainSelect, QueryResult> subQueryAnalyzer;
    final Set<String> referencedTables = new LinkedHashSet<>();
    final Set<String> unmappedTables = new LinkedHashSet<>();
    final List<ViewJoinEdge> joins = new ArrayList<>();
    final List<ViewPredicate> predicates = new ArrayList<>();
    final List<String> groupByColumns = new ArrayList<>();
    final List<String> warnings = new ArrayList<>();
    final Set<String> leftJoinedTables = new LinkedHashSet<>();
    final Map<String, TableDef> tableAliases = new LinkedHashMap<>();
    final Map<String, CteInfo> cteAliases = new LinkedHashMap<>();
    final List<TableDef> tablesInOrder = new ArrayList<>();

    ViewQueryScope(
            SchemaModel schema,
            Map<String, CteInfo> cteMap,
            Function<PlainSelect, QueryResult> subQueryAnalyzer
    ) {
        this.schema = schema;
        this.cteMap = cteMap;
        this.subQueryAnalyzer = subQueryAnalyzer;
    }

    String primaryTableName() {
        return referencedTables.isEmpty() ? null : referencedTables.iterator().next();
    }

    String registerFromItem(FromItem item) {
        if (item instanceof Table t) {
            String rawName = ViewSqlLiterals.cleanIdentifier(t.getUnquotedName());
            String rawSchema = t.getSchemaName() != null ? ViewSqlLiterals.cleanIdentifier(t.getUnquotedSchemaName()) : null;
            String alias = t.getAlias() != null ? ViewSqlLiterals.cleanIdentifier(t.getAlias().getUnquotedName()) : null;

            if (rawSchema == null && cteMap.containsKey(rawName.toUpperCase(Locale.ROOT))) {
                return inlineCte(cteMap.get(rawName.toUpperCase(Locale.ROOT)), alias != null ? alias : rawName);
            }
            Optional<TableDef> found = rawSchema != null
                    ? schema.findTable(rawSchema + "." + rawName).or(() -> schema.findTable(rawName))
                    : schema.findTable(rawName);
            if (found.isEmpty()) {
                String display = rawSchema != null ? rawSchema + "." + rawName : rawName;
                unmappedTables.add(display);
                warnings.add("Table '" + display + "' referenced by view was not found in schema.");
                return null;
            }
            TableDef td = found.get();
            referencedTables.add(td.id().qualifiedName());
            tablesInOrder.add(td);
            if (alias != null && !alias.isBlank()) tableAliases.put(alias.toUpperCase(Locale.ROOT), td);
            tableAliases.putIfAbsent(td.id().name().toUpperCase(Locale.ROOT), td);
            tableAliases.putIfAbsent(td.id().sqlName().toUpperCase(Locale.ROOT), td);
            return td.id().qualifiedName();
        }
        if (item instanceof ParenthesedSelect ps && ps.getSelect() != null) {
            Select sub = unwrapSelect(ps.getSelect());
            if (sub instanceof PlainSelect subPs) {
                QueryResult subRes = subQueryAnalyzer.apply(subPs);
                String alias = ps.getAlias() != null ? ViewSqlLiterals.cleanIdentifier(ps.getAlias().getUnquotedName()) : "subquery";
                TableDef primary = subRes.referencedTables().isEmpty() ? null
                        : schema.findTable(subRes.referencedTables().iterator().next()).orElse(null);
                CteInfo inline = new CteInfo(
                        alias,
                        new ArrayList<>(subRes.referencedTables()),
                        new ArrayList<>(subRes.unmappedTables()),
                        subRes.joins(),
                        subRes.predicates(),
                        subRes.groupByColumns(),
                        subRes.warnings(),
                        buildCteColumnMap(subRes.projections(), schema),
                        primary
                );
                return inlineCte(inline, alias);
            }
        }
        warnings.add("Unsupported FROM clause item: " + item);
        return null;
    }

    private String inlineCte(CteInfo cte, String alias) {
        referencedTables.addAll(cte.referencedTables());
        unmappedTables.addAll(cte.unmappedTables());
        joins.addAll(cte.joins());
        predicates.addAll(cte.predicates());
        groupByColumns.addAll(cte.groupByColumns());
        warnings.addAll(cte.warnings());
        cteAliases.put(alias.toUpperCase(Locale.ROOT), cte);
        cteAliases.putIfAbsent(cte.name().toUpperCase(Locale.ROOT), cte);
        for (String tbl : cte.referencedTables()) {
            schema.findTable(tbl).ifPresent(td -> {
                tablesInOrder.add(td);
                tableAliases.putIfAbsent(td.id().name().toUpperCase(Locale.ROOT), td);
            });
        }
        return cte.primaryTable() != null ? cte.primaryTable().id().qualifiedName() : null;
    }

    @Override
    public ColumnRef resolveColumn(Column col) {
        if (col == null || col.getColumnName() == null) return null;
        String colName = ViewSqlLiterals.cleanIdentifier(col.getUnquotedColumnName());
        String qualifier = col.getTable() != null && col.getTable().getName() != null
                ? ViewSqlLiterals.cleanIdentifier(col.getTable().getUnquotedName()) : null;

        if (qualifier != null && !qualifier.isBlank()) {
            String qKey = qualifier.toUpperCase(Locale.ROOT);
            CteInfo cte = cteAliases.get(qKey);
            if (cte != null) {
                CteColumn mapped = cte.columnMap().get(colName.toUpperCase(Locale.ROOT));
                if (mapped != null) return mapped.target();
                if (cte.primaryTable() != null) {
                    return cte.primaryTable().findColumn(colName).map(c -> new ColumnRef(cte.primaryTable(), c)).orElse(null);
                }
                return null;
            }
            TableDef td = tableAliases.get(qKey);
            return td != null ? td.findColumn(colName).map(c -> new ColumnRef(td, c)).orElse(null) : null;
        }

        for (CteInfo cte : cteAliases.values()) {
            CteColumn mapped = cte.columnMap().get(colName.toUpperCase(Locale.ROOT));
            if (mapped != null) return mapped.target();
        }
        for (TableDef td : tablesInOrder) {
            Optional<ColumnDef> cd = td.findColumn(colName);
            if (cd.isPresent()) return new ColumnRef(td, cd.get());
        }
        return null;
    }

    @Override
    public void addImplicitInnerJoin(ColumnRef left, ColumnRef right, String rawCondition) {
        String lt = left.tableName();
        String rt = right.tableName();
        ViewJoinEdge inner = new ViewJoinEdge(lt, left.columnName(), rt, right.columnName(), ViewJoinKind.INNER, rawCondition);
        for (int i = 0; i < joins.size(); i++) {
            ViewJoinEdge existing = joins.get(i);
            boolean samePair = existing.kind() == ViewJoinKind.CROSS
                    && ((lt.equalsIgnoreCase(existing.leftTable()) && rt.equalsIgnoreCase(existing.rightTable()))
                    || (lt.equalsIgnoreCase(existing.rightTable()) && rt.equalsIgnoreCase(existing.leftTable())));
            if (samePair) {
                joins.set(i, inner);
                return;
            }
        }
        joins.add(inner);
    }

    @Override
    public String resolveChildTableForCount() {
        for (ViewJoinEdge edge : joins) {
            if (edge.leftTable() == null || edge.rightTable() == null) continue;
            Optional<TableDef> rightTd = schema.findTable(edge.rightTable());
            Optional<TableDef> leftTd = schema.findTable(edge.leftTable());
            if (rightTd.isPresent() && leftTd.isPresent()) {
                if (hasFkTo(rightTd.get(), leftTd.get())) return rightTd.get().id().qualifiedName();
                if (hasFkTo(leftTd.get(), rightTd.get())) return leftTd.get().id().qualifiedName();
            }
        }
        if (!groupByColumns.isEmpty()) {
            Set<String> groupedTables = new LinkedHashSet<>();
            for (String g : groupByColumns) {
                int dot = g.lastIndexOf('.');
                if (dot > 0) groupedTables.add(g.substring(0, dot).toUpperCase(Locale.ROOT));
            }
            for (String tbl : referencedTables) {
                if (!groupedTables.contains(tbl.toUpperCase(Locale.ROOT))) return tbl;
            }
        }
        return joins.isEmpty() ? primaryTableName()
                : (joins.getFirst().rightTable() != null ? joins.getFirst().rightTable() : primaryTableName());
    }

    @Override
    public void addWarning(String warning) {
        warnings.add(warning);
    }

    TableDef findOtherTableWithColumn(String excludeQualified, String colName) {
        for (TableDef td : tablesInOrder) {
            if (!td.id().qualifiedName().equalsIgnoreCase(excludeQualified) && td.findColumn(colName).isPresent()) {
                return td;
            }
        }
        return null;
    }

    void expandStarForAlias(String alias, List<ViewProjection> out) {
        if (alias == null) return;
        String key = alias.toUpperCase(Locale.ROOT);
        CteInfo cte = cteAliases.get(key);
        if (cte != null && !cte.columnMap().isEmpty()) {
            for (CteColumn cc : cte.columnMap().values()) {
                ColumnRef ref = cc.target();
                out.add(new ViewProjection(cc.outputAlias(), ref.tableName(), ref.columnName(), alias + "." + cc.outputAlias()));
            }
            return;
        }
        TableDef td = tableAliases.get(key);
        if (td != null) {
            for (ColumnDef col : td.columns()) {
                out.add(new ViewProjection(col.name(), td.id().qualifiedName(), col.name(), alias + "." + col.name()));
            }
        }
    }

    void expandAllStars(List<ViewProjection> out) {
        Set<String> emittedTables = new LinkedHashSet<>();
        for (TableDef td : tablesInOrder) {
            if (emittedTables.add(td.id().canonicalKey())) {
                for (ColumnDef col : td.columns()) {
                    out.add(new ViewProjection(col.name(), td.id().qualifiedName(), col.name(), td.id().name() + "." + col.name()));
                }
            }
        }
    }

    static Map<String, CteColumn> buildCteColumnMap(List<ViewProjection> projs, SchemaModel schema) {
        Map<String, CteColumn> map = new LinkedHashMap<>();
        for (ViewProjection p : projs) {
            if (p.sourceTable() != null && p.sourceColumn() != null && !p.outputAlias().isBlank()) {
                schema.findTable(p.sourceTable()).ifPresent(td -> td.findColumn(p.sourceColumn())
                        .ifPresent(cd -> map.put(p.outputAlias().toUpperCase(Locale.ROOT),
                                new CteColumn(p.outputAlias(), new ColumnRef(td, cd)))));
            }
        }
        return map;
    }

    static Select unwrapSelect(Select s) {
        Select cur = s;
        while (cur instanceof ParenthesedSelect ps && ps.getSelect() != null) {
            cur = ps.getSelect();
        }
        return cur;
    }

    private static boolean hasFkTo(TableDef child, TableDef parent) {
        for (ForeignKeyDef fk : child.foreignKeys()) {
            if (fk.targetTable().equals(parent.id())) return true;
        }
        return false;
    }
}
