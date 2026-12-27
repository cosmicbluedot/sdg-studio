import {
  type DialectType,
  formatDialectLabel,
  formatSqlTableName,
  formatTableId,
  type LogicalForeignKeyConfig,
  type ProjectConfig,
  type TableDef,
} from '../../types';
import type { BusinessRuleSectionId } from '../BusinessRulesPanel';

export const DIALECT_OPTIONS: { value: DialectType; label: string }[] = [
  { value: 'DB2_ZOS', label: 'IBM DB2 for z/OS' },
  { value: 'DB2_LUW', label: 'IBM DB2 LUW (Linux/Unix/Windows)' },
  { value: 'SQL_SERVER', label: 'Microsoft SQL Server' },
  { value: 'POSTGRESQL', label: 'PostgreSQL' },
  { value: 'MYSQL', label: 'MySQL' },
  { value: 'MARIADB', label: 'MariaDB' },
  { value: 'COCKROACHDB', label: 'CockroachDB' },
  { value: 'DUCKDB', label: 'DuckDB' },
  { value: 'CLICKHOUSE', label: 'ClickHouse' },
  { value: 'ORACLE', label: 'Oracle Database' },
  { value: 'GENERIC', label: 'Generic SQL' },
];

export function buildDialectOptions(dynamicDialects?: readonly string[]): { value: string; label: string }[] {
  const seen = new Set<string>();
  const out: { value: string; label: string }[] = [];
  for (const opt of DIALECT_OPTIONS) {
    const key = String(opt.value).trim().toUpperCase();
    if (!seen.has(key)) {
      seen.add(key);
      out.push({ value: String(opt.value), label: opt.label });
    }
  }
  for (const raw of dynamicDialects ?? []) {
    const id = raw.trim().toUpperCase();
    if (id && !seen.has(id)) {
      seen.add(id);
      out.push({ value: id, label: formatDialectLabel(id) });
    }
  }
  return out;
}

const DS_COLORS = ['indigo', 'teal', 'violet', 'orange', 'cyan', 'grape'];

export function dataSourceColor(index: number): string {
  return DS_COLORS[index % DS_COLORS.length];
}

export function summarizeJdbcUrl(url?: string): string | null {
  if (!url) return null;
  const cleaned = url.replace(/^jdbc:/i, '').split('?')[0];
  return cleaned.length > 54 ? cleaned.slice(0, 51) + '...' : cleaned;
}

export type TableRoleFilter = 'all' | 'in_scope' | 'rules' | 'roots' | 'children';
export type TableViewMode = 'cards' | 'list';

export interface TableRuleBadge {
  label: string;
  color: string;
  section: BusinessRuleSectionId;
}

export interface SuggestedCrossMapping {
  name: string;
  childTable: string;
  parentTable: string;
  column: string;
}

export function getTableRuleBadges(t: TableDef, config: ProjectConfig): TableRuleBadge[] {
  const fq = formatTableId(t.id);
  const tc = config.tables?.[fq] ?? config.tables?.[formatSqlTableName(t.id)] ?? config.tables?.[t.id.name];
  if (!tc) return [];
  const tags: TableRuleBadge[] = [];
  if (tc.lifecycleChain?.steps?.length) {
    tags.push({ label: `Step History (${tc.lifecycleChain.steps.length})`, color: 'teal', section: 'lifecycle' });
  }
  if (tc.stateMachine?.states?.length) {
    tags.push({ label: `Branching Flow (${tc.stateMachine.states.length})`, color: 'gray', section: 'state-machine' });
  }
  if ((tc.parentCardinalityRules?.length ?? 0) > 0) {
    tags.push({ label: `Child Count (${tc.parentCardinalityRules!.length})`, color: 'indigo', section: 'cardinality' });
  }
  if ((tc.siblingSplits?.length ?? 0) > 0) {
    tags.push({ label: 'Exact Total', color: 'gray', section: 'splits' });
  }
  if ((tc.scopedForeignKeys?.length ?? 0) > 0) {
    tags.push({ label: `Same Owner (${tc.scopedForeignKeys!.length})`, color: 'gray', section: 'scoped-fk' });
  }
  if ((tc.nonOverlappingRanges?.length ?? 0) > 0) {
    tags.push({ label: `No Overlap (${tc.nonOverlappingRanges!.length})`, color: 'orange', section: 'intervals' });
  }
  if ((tc.exclusiveGroups?.length ?? 0) > 0) {
    tags.push({ label: 'Either / Or', color: 'orange', section: 'xor' });
  }
  if ((tc.logicalUniqueKeys?.length ?? 0) > 0) {
    tags.push({ label: 'No Duplicates', color: 'gray', section: 'unique' });
  }
  if ((tc.rowInvariants?.length ?? 0) > 0) {
    tags.push({ label: `Row Check (${tc.rowInvariants!.length})`, color: 'gray', section: 'row-rules' });
  }
  if ((tc.linkedColumns?.length ?? 0) > 0) {
    tags.push({ label: `Linked Stats (${tc.linkedColumns!.length})`, color: 'indigo', section: 'linked-columns' });
  }
  if ((tc.nullGroups?.length ?? 0) > 0) {
    tags.push({ label: `Blank Group (${tc.nullGroups!.length})`, color: 'gray', section: 'null-groups' });
  }
  if ((tc.timeSeriesDrifts?.length ?? 0) > 0) {
    tags.push({ label: `Time Drift (${tc.timeSeriesDrifts!.length})`, color: 'gray', section: 'time-series' });
  }
  if ((tc.categoricalDependencies?.length ?? 0) > 0) {
    tags.push({ label: `Category CPT (${tc.categoricalDependencies!.length})`, color: 'gray', section: 'cat-deps' });
  }
  if (tc.selfRefHierarchy != null) {
    tags.push({ label: `Tree ≤ ${tc.selfRefHierarchy.maxDepth ?? 5}`, color: 'indigo', section: 'hierarchy' });
  }
  return tags;
}

export function getTableRowSummary(t: TableDef, config: ProjectConfig): { text: string; muted?: boolean } {
  const fq = formatTableId(t.id);
  const tc = config.tables?.[fq] ?? config.tables?.[formatSqlTableName(t.id)] ?? config.tables?.[t.id.name];
  const mode = tc?.mode ?? 'GENERATE';
  if (mode === 'SKIP') return { text: 'Skipped', muted: true };
  if (mode === 'SEED_FILE') return { text: `CSV (${tc?.seedFile || 'seed'})` };
  if (mode === 'EXISTING_DB') return { text: 'Live DB lookup' };
  if (tc?.lifecycleChain?.steps?.length) return { text: 'Auto (lifecycle)' };
  if (tc?.stateMachine?.states?.length) return { text: 'Auto (state machine)' };
  if ((tc?.parentCardinalityRules?.length ?? 0) > 0) return { text: 'Auto (conditional)' };
  if (tc?.minPerParent != null && tc?.maxPerParent != null) {
    return { text: `${tc.minPerParent}–${tc.maxPerParent}× / parent` };
  }
  return { text: `${tc?.rows ?? config.defaultRows ?? 100} rows` };
}

export function computeSuggestedCrossMappings(
  tables: TableDef[],
  dataSourceCount: number,
  mappings: LogicalForeignKeyConfig[]
): SuggestedCrossMapping[] {
  if (dataSourceCount < 2) return [];
  const existingPairs = new Set(
    mappings.map(
      (m) => `${m.sourceTable.toLowerCase()}|${m.sourceColumns.join(',').toLowerCase()}|${m.targetTable.toLowerCase()}`
    )
  );
  const keySuffix = /(_code|_no|_num|_number|_key|_id)$/i;
  const out: SuggestedCrossMapping[] = [];

  for (const parent of tables) {
    const parentFq = formatTableId(parent.id);
    const parentNameClean = parent.id.name.toLowerCase().replace(/s$/, '');
    for (const pCol of parent.columns) {
      if (!keySuffix.test(pCol.name)) continue;
      const colStem = pCol.name.toLowerCase().replace(keySuffix, '');
      if (!colStem || (!parentNameClean.includes(colStem) && !colStem.includes(parentNameClean))) continue;

      for (const child of tables) {
        if (child.id.dataSource === parent.id.dataSource) continue;
        const childFq = formatTableId(child.id);
        const matchingChildCol = child.columns.find((c) => c.name.toLowerCase() === pCol.name.toLowerCase());
        if (!matchingChildCol) continue;

        const pairKey = `${childFq.toLowerCase()}|${matchingChildCol.name.toLowerCase()}|${parentFq.toLowerCase()}`;
        if (existingPairs.has(pairKey)) continue;
        existingPairs.add(pairKey);

        out.push({
          name: `MAP_${child.id.name.toUpperCase()}_TO_${parent.id.name.toUpperCase()}`,
          childTable: childFq,
          parentTable: parentFq,
          column: matchingChildCol.name,
        });
      }
    }
  }
  return out.slice(0, 6);
}
