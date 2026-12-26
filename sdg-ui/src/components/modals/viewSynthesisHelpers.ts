import {
  type ColumnDef,
  formatSqlTableName,
  formatTableId,
  type TableDef,
  type ViewPredicateStatus,
} from '../../types';

function isNumericColumn(col: ColumnDef): boolean {
  const t = col.logicalType.toUpperCase();
  return t === 'INTEGER' || t === 'BIGINT' || t === 'DECIMAL' || t === 'DOUBLE' || t === 'FLOAT' || t === 'SMALLINT';
}

function isStringColumn(col: ColumnDef): boolean {
  const t = col.logicalType.toUpperCase();
  return t === 'VARCHAR' || t === 'CHAR' || t === 'TEXT' || t === 'NVARCHAR' || t === 'STRING';
}

function buildSampleWhereClause(alias: string, cols: ColumnDef[], pkSet: Set<string>): string {
  const statusCol = cols.find(
    (c) => !pkSet.has(c.name) && isStringColumn(c) && /status|state|tier|type|category|region/i.test(c.name)
  );
  const numCol = cols.find((c) => !pkSet.has(c.name) && isNumericColumn(c) && !/id$/i.test(c.name));
  const clauses: string[] = [];
  if (statusCol) clauses.push(`${alias}.${statusCol.name} IN ('ACTIVE', 'OPEN')`);
  if (numCol) clauses.push(`${alias}.${numCol.name} >= 50`);
  if (clauses.length === 0) {
    const firstNonPk = cols.find((c) => !pkSet.has(c.name)) ?? cols[0];
    if (firstNonPk) {
      clauses.push(
        isNumericColumn(firstNonPk) ? `${alias}.${firstNonPk.name} >= 10` : `${alias}.${firstNonPk.name} IS NOT NULL`
      );
    }
  }
  return clauses.join('\n  AND ');
}

/** Builds a realistic CREATE VIEW sample tailored to the active project's first FK pair or single table. */
export function buildSampleViewSql(tables: readonly TableDef[]): string {
  if (tables.length === 0) {
    return "CREATE VIEW v_sample_data AS\nSELECT id, status, amount\nFROM orders\nWHERE status = 'ACTIVE' AND amount >= 50;";
  }

  const byId = new Map(tables.map((t) => [formatTableId(t.id), t]));
  for (const child of tables) {
    const childId = formatTableId(child.id);
    const fk = child.foreignKeys.find((f) => {
      const targetId = formatTableId(f.targetTable);
      return targetId !== childId && byId.has(targetId) && f.sourceColumns.length > 0 && f.targetColumns.length > 0;
    });
    if (fk) {
      const parent = byId.get(formatTableId(fk.targetTable))!;
      const pName = formatSqlTableName(parent.id);
      const cName = formatSqlTableName(child.id);
      const pCols = parent.columns.slice(0, 2).map((c) => `p.${c.name}`);
      const cCols = child.columns
        .filter((c) => !fk.sourceColumns.includes(c.name))
        .slice(0, 3)
        .map((c) => `c.${c.name}`);
      const selectList = [...pCols, ...cCols].join(', ');
      const where = buildSampleWhereClause('c', child.columns, new Set(child.primaryKeyColumns));
      const viewSlug = `${parent.id.name}_${child.id.name}`.toLowerCase().replace(/[^a-z0-9_]/g, '_');
      return (
        [
          `CREATE VIEW v_${viewSlug}_summary AS`,
          `SELECT ${selectList || 'c.*'}`,
          `FROM ${cName} c`,
          `JOIN ${pName} p ON c.${fk.sourceColumns[0]} = p.${fk.targetColumns[0]}`,
          ...(where ? [`WHERE ${where}`] : []),
        ].join('\n') + ';'
      );
    }
  }

  const first = tables[0];
  const tblName = formatSqlTableName(first.id);
  const cols = first.columns
    .slice(0, 4)
    .map((c) => `t.${c.name}`)
    .join(', ');
  const where = buildSampleWhereClause('t', first.columns, new Set(first.primaryKeyColumns));
  const viewSlug = first.id.name.toLowerCase().replace(/[^a-z0-9_]/g, '_');
  return (
    [
      `CREATE VIEW v_${viewSlug}_slice AS`,
      `SELECT ${cols || 't.*'}`,
      `FROM ${tblName} t`,
      ...(where ? [`WHERE ${where}`] : []),
    ].join('\n') + ';'
  );
}

export function predicateStatusBadge(status: ViewPredicateStatus): { color: string; label: string } {
  switch (status) {
    case 'ENFORCED':
      return { color: 'teal', label: 'ENFORCED' };
    case 'APPROXIMATED':
      return { color: 'orange', label: 'APPROXIMATED' };
    case 'UNSUPPORTED_MANUAL':
      return { color: 'gray', label: 'UNSUPPORTED_MANUAL' };
  }
}

export function normalizeImportedViewSql(qualifiedName: string, definitionSql: string): string {
  const trimmed = definitionSql.trim();
  if (/^create\s+(or\s+replace\s+)?view\b/i.test(trimmed)) {
    return trimmed;
  }
  return `CREATE VIEW ${qualifiedName} AS\n${trimmed}`;
}
