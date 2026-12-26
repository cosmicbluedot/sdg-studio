import {
  type ForeignKeyDef,
  formatSqlTableName,
  formatTableId,
  type ProjectConfig,
  type SchemaResponse,
  type TableConfig,
  type TableDef,
} from '../../types';

export type LayoutDirection = 'LR' | 'TD';

export const DEFAULT_VISIBLE_COLS = 10;
export const ER_CARD_WIDTH = 288;
export const ER_HEADER_HEIGHT = 56;
export const ER_RULES_STRIP_HEIGHT = 26;
export const ER_COL_ROW_HEIGHT = 26;
export const ER_EXPAND_ROW_HEIGHT = 26;
export const ER_GROUP_HEADER_HEIGHT = 38;
export const ER_GROUP_PAD_X = 24;
export const ER_GROUP_PAD_Y = 20;
export const ER_SUPER_NODE_WIDTH = 300;
export const ER_SUPER_NODE_HEIGHT = 92;

export interface PortalStubInfo {
  fkName: string;
  hubTableId: string;
  hubShortLabel: string;
  dsColor: string;
}

export interface EdgeMeta extends Record<string, unknown> {
  parentCol?: string;
  childCol?: string;
  fkName: string;
  parentTable: string;
  childTable: string;
  parentCols: string[];
  childCols: string[];
  crossSource: boolean;
  isSelf: boolean;
  cardinalityLabel: string;
  columnPairLabel: string;
  skewLabel: string;
  isHubEdge?: boolean;
  isSuppressedHubEdge?: boolean;
  isMetaEdge?: boolean;
  sourceX?: number;
  sourceY?: number;
  targetX?: number;
  targetY?: number;
}

export interface SchemaGroupNodeData extends Record<string, unknown> {
  groupKey: string;
  label: string;
  subtitle?: string;
  accentColor: string;
  tableCount: number;
  externalFkCount: number;
  collapsed: boolean;
  isStandaloneTray?: boolean;
  isHubLane?: boolean;
  frameWidth: number;
  frameHeight: number;
  onToggleGroup: (groupKey: string) => void;
  onFitGroup: (groupKey: string) => void;
}

export interface TableNodeData extends Record<string, unknown> {
  table: TableDef;
  dsColor: string;
  isMultiDs: boolean;
  rowsLabel: string;
  mode: string;
  isSelected: boolean;
  dimmed: boolean;
  direction: LayoutDirection;
  pkSet: Set<string>;
  fkSet: Set<string>;
  connectedColSet: Set<string>;
  highlightedColSet: Set<string>;
  ruleChips: string[];
  showRulesOverlay: boolean;
  expanded: boolean;
  canEdit: boolean;
  cardHeight?: number;
  isStarHub?: boolean;
  starHubRefCount?: number;
  hubWiresExpanded?: boolean;
  onToggleHubWires?: (hubId: string) => void;
  portalStubsByCol?: Map<string, PortalStubInfo[]>;
  hiddenPortalStubCount?: number;
  onPortalJump?: (fromTableId: string, targetHubId: string) => void;
  onToggleExpand: (nodeId: string) => void;
  onColumnClick: (nodeId: string, colName: string) => void;
}

export interface ComputeHierarchicalLayoutParams {
  schema: SchemaResponse;
  config: ProjectConfig;
  direction: LayoutDirection;
  expandedSet: Set<string>;
  visibleTableIdSet: Set<string>;
  selectedTable: string | null;
  inspectTableId: string | null;
  isMultiDs: boolean;
  dsIndexMap: Map<string, number>;
  isDark: boolean;
  connectedColsByTable: Map<string, Set<string>>;
  tableById: Map<string, TableDef>;
  showRulesOverlay: boolean;
  showColumnLabels: boolean;
  canEdit: boolean;
  onToggleExpand: (nodeId: string) => void;
  onColumnClick: (nodeId: string, colName: string) => void;
}

export interface NodeHighlightParams {
  hoveredId: string | null;
  hoveredEdgeMeta: EdgeMeta | null;
  inspectEdgeMeta: EdgeMeta | null;
  selectedTable: string | null;
  inspectTableId: string | null;
  neighborsByTable: Map<string, Set<string>>;
  expandedTables: Set<string>;
  showRulesOverlay: boolean;
}

export interface EdgeHighlightParams {
  hoveredId: string | null;
  hoveredEdgeId: string | null;
  inspectEdgeMeta: EdgeMeta | null;
  expandedTables: Set<string>;
  tableById: Map<string, TableDef>;
  showColumnLabels: boolean;
}

export function parseColFromHandle(handleId?: string | null): string | null {
  if (!handleId?.startsWith('col:')) return null;
  const lastColon = handleId.lastIndexOf(':');
  if (lastColon <= 4) return null;
  return handleId.slice(4, lastColon);
}

export function resolveColumnHandle(
  table: TableDef | undefined,
  colName: string | undefined,
  side: 'L' | 'R',
  expanded: boolean
): string {
  if (!table || !colName) return `tbl:${side}`;
  const upper = colName.toUpperCase();
  const idx = table.columns.findIndex((c) => c.name.toUpperCase() === upper);
  if (idx >= 0 && (expanded || idx < DEFAULT_VISIBLE_COLS)) {
    return `col:${table.columns[idx].name}:${side}`;
  }
  return `tbl:${side}`;
}

export function resolveTableConfig(table: TableDef, config: ProjectConfig): TableConfig | undefined {
  const fq = formatTableId(table.id);
  return config.tables?.[fq] ?? config.tables?.[formatSqlTableName(table.id)] ?? config.tables?.[table.id.name];
}

export function collectRuleChips(tc: TableConfig | undefined): string[] {
  if (!tc) return [];
  const chips: string[] = [];
  if (tc.selfRefHierarchy != null) chips.push(`Tree ≤ ${tc.selfRefHierarchy.maxDepth ?? 5}`);
  if ((tc.parentCardinalityRules?.length ?? 0) > 0) chips.push(`Child Count (${tc.parentCardinalityRules!.length})`);
  if (tc.lifecycleChain?.steps?.length) chips.push(`Step History (${tc.lifecycleChain.steps.length})`);
  if (tc.stateMachine?.states?.length) chips.push(`Workflow (${tc.stateMachine.states.length})`);
  if ((tc.siblingSplits?.length ?? 0) > 0) chips.push('Exact Total');
  if ((tc.scopedForeignKeys?.length ?? 0) > 0) chips.push('Same Owner');
  if ((tc.nonOverlappingRanges?.length ?? 0) > 0) chips.push('No Overlap');
  if ((tc.exclusiveGroups?.length ?? 0) > 0) chips.push('Either / Or');
  if ((tc.logicalUniqueKeys?.length ?? 0) > 0) chips.push('No Duplicates');
  if ((tc.rowInvariants?.length ?? 0) > 0) chips.push(`Row Check (${tc.rowInvariants!.length})`);
  if ((tc.linkedColumns?.length ?? 0) > 0) chips.push('Linked Stats');
  if ((tc.nullGroups?.length ?? 0) > 0) chips.push('Blank Group');
  if ((tc.timeSeriesDrifts?.length ?? 0) > 0) chips.push('AR(1) Drift');
  if ((tc.categoricalDependencies?.length ?? 0) > 0) chips.push('CPT');
  return chips;
}

export function summarizeEdgeCardinality(
  childTable: TableDef,
  tc: TableConfig | undefined,
  fk: ForeignKeyDef,
  isSelf: boolean
): string {
  if (isSelf) {
    return tc?.selfRefHierarchy?.maxDepth ? `tree ≤ ${tc.selfRefHierarchy.maxDepth}` : 'self-ref';
  }
  const cross = fk.sourceTable.dataSource !== fk.targetTable.dataSource || fk.logical;
  const suffix = cross ? ' · mapped' : '';
  if (tc?.lifecycleChain?.steps?.length) return `1 : chain${suffix}`;
  if (tc?.stateMachine?.states?.length) return `1 : flow${suffix}`;
  if ((tc?.parentCardinalityRules?.length ?? 0) > 0) {
    const mins = tc!.parentCardinalityRules!.map((r) => r.minPerParent ?? 0);
    const maxs = tc!.parentCardinalityRules!.map((r) => r.maxPerParent ?? 0);
    return `1 : ${Math.min(...mins)}–${Math.max(...maxs)}${suffix}`;
  }
  if (tc?.minPerParent != null && tc?.maxPerParent != null) {
    return tc.minPerParent === tc.maxPerParent
      ? `1 : ${tc.minPerParent}${suffix}`
      : `1 : ${tc.minPerParent}–${tc.maxPerParent}${suffix}`;
  }
  const fkCol = fk.sourceColumns[0];
  const colDef = childTable.columns.find((c) => c.name.toUpperCase() === fkCol?.toUpperCase());
  const nullablePrefix = colDef?.nullable ? '0..1' : '1';
  return `${nullablePrefix} : N${suffix}`;
}

export function estimateCardHeight(table: TableDef, expanded: boolean, hasRuleStrip: boolean): number {
  const visible = expanded ? table.columns.length : Math.min(table.columns.length, DEFAULT_VISIBLE_COLS);
  const hasFooter = table.columns.length > DEFAULT_VISIBLE_COLS;
  return (
    ER_HEADER_HEIGHT +
    (hasRuleStrip ? ER_RULES_STRIP_HEIGHT : 0) +
    visible * ER_COL_ROW_HEIGHT +
    (hasFooter ? ER_EXPAND_ROW_HEIGHT : 0)
  );
}

export function computeHierarchyLevels(tables: TableDef[]): Map<string, number> {
  const tableSet = new Set(tables.map((t) => formatTableId(t.id)));
  const parentsMap = new Map<string, string[]>();

  for (const t of tables) {
    const id = formatTableId(t.id);
    const parents = t.foreignKeys.map((fk) => formatTableId(fk.targetTable)).filter((p) => p !== id && tableSet.has(p));
    parentsMap.set(id, parents);
  }

  const levels = new Map<string, number>();
  const visiting = new Set<string>();

  function depthOf(id: string): number {
    if (levels.has(id)) return levels.get(id)!;
    if (visiting.has(id)) return 0;
    visiting.add(id);
    const parents = parentsMap.get(id) ?? [];
    const d = parents.length === 0 ? 0 : Math.max(...parents.map(depthOf)) + 1;
    visiting.delete(id);
    levels.set(id, d);
    return d;
  }

  for (const t of tables) depthOf(formatTableId(t.id));
  return levels;
}

export function formatDataSourceBadge(name: string, dialectLabel: string): string {
  return name.toLowerCase().includes(dialectLabel.toLowerCase()) ? name : `${name} (${dialectLabel})`;
}

export function computeTableGraphMaps(tables: TableDef[]): {
  neighborsByTable: Map<string, Set<string>>;
  connectedColsByTable: Map<string, Set<string>>;
} {
  const neighbors = new Map<string, Set<string>>();
  const cols = new Map<string, Set<string>>();
  const addCol = (tbl: string, colName: string) => {
    if (!cols.has(tbl)) cols.set(tbl, new Set());
    cols.get(tbl)!.add(colName.toUpperCase());
  };
  for (const t of tables) {
    const child = formatTableId(t.id);
    if (!neighbors.has(child)) neighbors.set(child, new Set([child]));
    for (const fk of t.foreignKeys) {
      const parent = formatTableId(fk.targetTable);
      neighbors.get(child)!.add(parent);
      if (!neighbors.has(parent)) neighbors.set(parent, new Set([parent]));
      neighbors.get(parent)!.add(child);
      for (const c of fk.sourceColumns) addCol(child, c);
      for (const c of fk.targetColumns) addCol(parent, c);
    }
  }
  return { neighborsByTable: neighbors, connectedColsByTable: cols };
}
