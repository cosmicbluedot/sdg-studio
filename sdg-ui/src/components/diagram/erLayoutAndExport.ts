import { type Edge, MarkerType, type Node } from '@xyflow/react';
import {
  type ForeignKeyDef,
  formatSqlTableName,
  formatTableId,
  type ProjectConfig,
  type SchemaResponse,
  type TableConfig,
  type TableDef,
} from '../../types';
import { formatSqlType } from '../../utils/sqlTypeFormat';
import { dataSourceColor } from '../DataSourcesView';

export type LayoutDirection = 'LR' | 'TD';

export const DEFAULT_VISIBLE_COLS = 10;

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
  return 58 + (hasRuleStrip ? 30 : 0) + visible * 27 + (hasFooter ? 28 : 0);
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

export function computeHierarchicalLayout({
  schema,
  config,
  direction,
  expandedSet,
  visibleTableIdSet,
  selectedTable,
  inspectTableId,
  isMultiDs,
  dsIndexMap,
  isDark,
  connectedColsByTable,
  tableById,
  showRulesOverlay,
  showColumnLabels,
  canEdit,
  onToggleExpand,
  onColumnClick,
}: ComputeHierarchicalLayoutParams): { builtNodes: Node<TableNodeData>[]; builtEdges: Edge<EdgeMeta>[] } {
  const order = schema.plan?.insertOrder ?? [];
  const allOrdered = order.length > 0 ? order.map((tp) => tp.table) : schema.tables;
  const tables = allOrdered.filter((t) => visibleTableIdSet.has(formatTableId(t.id)));
  const levels = computeHierarchyLevels(tables);

  const byLevel = new Map<number, TableDef[]>();
  for (const t of tables) {
    const lvl = levels.get(formatTableId(t.id)) ?? 0;
    const list = byLevel.get(lvl) ?? [];
    list.push(t);
    byLevel.set(lvl, list);
  }

  const sortedLevels = Array.from(byLevel.entries()).sort((a, b) => a[0] - b[0]);
  const slotByTable = new Map<string, number>();

  const LR_COL_GAP = 470;
  const LR_VERT_GAP = 56;
  const TD_COL_GAP = 370;
  const TD_VERT_GAP = 104;

  const builtNodes: Node<TableNodeData>[] = [];
  let tdCurrentY = 40;

  for (const [lvl, levelTables] of sortedLevels) {
    levelTables.sort((a, b) => {
      const dsA = dsIndexMap.get(a.id.dataSource ?? '') ?? 0;
      const dsB = dsIndexMap.get(b.id.dataSource ?? '') ?? 0;
      if (dsA !== dsB) return dsA - dsB;
      const avgParent = (t: TableDef) => {
        const pSlots = t.foreignKeys
          .map((fk) => slotByTable.get(formatTableId(fk.targetTable)))
          .filter((v): v is number => v !== undefined);
        return pSlots.length > 0 ? pSlots.reduce((s, v) => s + v, 0) / pSlots.length : 0;
      };
      return avgParent(a) - avgParent(b);
    });

    const heights = levelTables.map((t) => {
      const chips = collectRuleChips(resolveTableConfig(t, config));
      return estimateCardHeight(t, expandedSet.has(formatTableId(t.id)), showRulesOverlay && chips.length > 0);
    });
    const totalColHeight = heights.reduce((sum, h) => sum + h, 0) + Math.max(0, heights.length - 1) * LR_VERT_GAP;
    let lrCurrentY = 300 - totalColHeight / 2;
    const maxLevelHeight = Math.max(220, ...heights);

    levelTables.forEach((t, idx) => {
      const fq = formatTableId(t.id);
      slotByTable.set(fq, idx);

      const tc = resolveTableConfig(t, config);
      const mode = tc?.mode ?? 'GENERATE';
      const rowsLabel =
        mode === 'SKIP'
          ? 'Skipped'
          : mode === 'SEED_FILE'
            ? 'CSV Seed'
            : mode === 'EXISTING_DB'
              ? 'Live DB'
              : tc?.lifecycleChain?.steps?.length
                ? 'Lifecycle'
                : tc?.stateMachine?.states?.length
                  ? 'Workflow'
                  : (tc?.parentCardinalityRules?.length ?? 0) > 0
                    ? 'Conditional'
                    : tc?.minPerParent != null && tc?.maxPerParent != null
                      ? `${tc.minPerParent}–${tc.maxPerParent}×`
                      : `${tc?.rows ?? config.defaultRows} rows`;

      const dsColor = t.id.dataSource ? dataSourceColor(dsIndexMap.get(t.id.dataSource) ?? 0) : 'indigo';
      const pkSet = new Set(t.primaryKeyColumns.map((c) => c.toUpperCase()));
      const fkSet = new Set(t.foreignKeys.flatMap((fk) => fk.sourceColumns.map((c) => c.toUpperCase())));
      const connectedColSet = connectedColsByTable.get(fq) ?? new Set<string>();
      const ruleChips = collectRuleChips(tc);

      const position =
        direction === 'LR'
          ? { x: lvl * LR_COL_GAP + 40, y: lrCurrentY }
          : { x: (idx - (levelTables.length - 1) / 2) * TD_COL_GAP + 460, y: tdCurrentY };
      lrCurrentY += heights[idx] + LR_VERT_GAP;

      builtNodes.push({
        id: fq,
        type: 'dbTable',
        draggable: true,
        position,
        data: {
          table: t,
          dsColor,
          isMultiDs,
          rowsLabel,
          mode,
          isSelected: selectedTable === fq || inspectTableId === fq,
          dimmed: false,
          direction,
          pkSet,
          fkSet,
          connectedColSet,
          highlightedColSet: new Set<string>(),
          ruleChips,
          showRulesOverlay,
          expanded: expandedSet.has(fq),
          canEdit,
          onToggleExpand,
          onColumnClick,
        },
      });
    });

    tdCurrentY += maxLevelHeight + TD_VERT_GAP;
  }

  const builtEdges: Edge<EdgeMeta>[] = [];
  for (const t of tables) {
    const childFq = formatTableId(t.id);
    const childCfg = resolveTableConfig(t, config);
    for (const fk of t.foreignKeys) {
      const parentFq = formatTableId(fk.targetTable);
      if (!visibleTableIdSet.has(parentFq)) continue;
      const parentTable = tableById.get(parentFq);
      const crossSource = fk.sourceTable.dataSource !== fk.targetTable.dataSource || fk.logical;
      const isSelf = parentFq === childFq;
      const parentCol = fk.targetColumns[0];
      const childCol = fk.sourceColumns[0];
      // Route self-referencing loops neatly outside the right side instead of crossing over rows
      const sourceHandle = resolveColumnHandle(parentTable, parentCol, 'R', expandedSet.has(parentFq));
      const targetHandle = resolveColumnHandle(t, childCol, isSelf ? 'R' : 'L', expandedSet.has(childFq));
      const cardinalityLabel = summarizeEdgeCardinality(t, childCfg, fk, isSelf);
      const columnPairLabel =
        fk.targetColumns.join(', ') === fk.sourceColumns.join(', ')
          ? `${fk.sourceColumns.join(', ')}${crossSource ? ' (mapped)' : ''}`
          : `${fk.targetColumns.join(', ')} → ${fk.sourceColumns.join(', ')}${crossSource ? ' (mapped)' : ''}`;
      const skewLabel = childCfg?.fkDistribution === 'ZIPF' ? '80/20 Skew (Zipf)' : 'Uniform';

      const meta: EdgeMeta = {
        parentCol,
        childCol,
        fkName: fk.name,
        parentTable: parentFq,
        childTable: childFq,
        parentCols: fk.targetColumns,
        childCols: fk.sourceColumns,
        crossSource,
        isSelf,
        cardinalityLabel,
        columnPairLabel,
        skewLabel,
      };

      builtEdges.push({
        id: `${childFq}->${parentFq}:${fk.name}`,
        source: parentFq,
        target: childFq,
        sourceHandle,
        targetHandle,
        data: meta,
        type: 'smoothstep',
        ...({ pathOptions: { offset: isSelf ? 48 : 26, borderRadius: 12 } } as Partial<Edge<EdgeMeta>>),
        label: showColumnLabels ? columnPairLabel : cardinalityLabel,
        animated: crossSource,
        zIndex: 20,
        markerEnd: {
          type: MarkerType.ArrowClosed,
          color: crossSource ? '#10b981' : '#6366f1',
        },
        style: crossSource
          ? { strokeWidth: 2, strokeDasharray: '6 4', stroke: '#10b981', cursor: 'pointer' }
          : { strokeWidth: 1.75, stroke: '#6366f1', cursor: 'pointer' },
        labelStyle: {
          fontSize: 10.5,
          fontWeight: 600,
          fontFamily: 'var(--mantine-font-family-monospace)',
          fill: isDark ? '#e4e4e7' : '#27272a',
        },
        labelShowBg: true,
        labelBgStyle: {
          fill: isDark ? '#181b22' : '#ffffff',
          fillOpacity: 0.96,
          stroke: crossSource ? '#10b981' : isDark ? '#2e323d' : '#d4d4d8',
          strokeWidth: 1,
        },
        labelBgPadding: [6, 3] as [number, number],
        labelBgBorderRadius: 6,
      });
    }
  }

  return { builtNodes, builtEdges };
}

export function applyNodeHighlightState(
  prevNodes: Node<TableNodeData>[],
  {
    hoveredId,
    hoveredEdgeMeta,
    inspectEdgeMeta,
    selectedTable,
    inspectTableId,
    neighborsByTable,
    expandedTables,
    showRulesOverlay,
  }: NodeHighlightParams
): Node<TableNodeData>[] {
  const edgeFocus = hoveredEdgeMeta ?? inspectEdgeMeta;
  const activeNeighbors = edgeFocus
    ? new Set([edgeFocus.parentTable, edgeFocus.childTable])
    : hoveredId
      ? (neighborsByTable.get(hoveredId) ?? new Set([hoveredId]))
      : null;

  return prevNodes.map((n) => {
    const hl = new Set<string>();
    if (edgeFocus) {
      if (n.id === edgeFocus.parentTable) {
        for (const c of edgeFocus.parentCols) hl.add(c.toUpperCase());
      }
      if (n.id === edgeFocus.childTable) {
        for (const c of edgeFocus.childCols) hl.add(c.toUpperCase());
      }
    }
    return {
      ...n,
      data: {
        ...n.data,
        isSelected: selectedTable === n.id || inspectTableId === n.id,
        dimmed: activeNeighbors != null && !activeNeighbors.has(n.id),
        highlightedColSet: hl,
        showRulesOverlay,
        expanded: expandedTables.has(n.id),
      },
    };
  });
}

export function applyEdgeHighlightState(
  prevEdges: Edge<EdgeMeta>[],
  { hoveredId, hoveredEdgeId, inspectEdgeMeta, expandedTables, tableById, showColumnLabels }: EdgeHighlightParams
): Edge<EdgeMeta>[] {
  return prevEdges.map((e) => {
    const meta = e.data;
    const isEdgeActive =
      (hoveredEdgeId != null && e.id === hoveredEdgeId) ||
      (inspectEdgeMeta != null &&
        meta?.fkName === inspectEdgeMeta.fkName &&
        meta?.childTable === inspectEdgeMeta.childTable);
    const connected = hoveredEdgeId
      ? e.id === hoveredEdgeId
      : !hoveredId || e.source === hoveredId || e.target === hoveredId;
    const sourceHandle = resolveColumnHandle(
      tableById.get(e.source),
      meta?.parentCol,
      'R',
      expandedTables.has(e.source)
    );
    const targetHandle = resolveColumnHandle(
      tableById.get(e.target),
      meta?.childCol,
      meta?.isSelf ? 'R' : 'L',
      expandedTables.has(e.target)
    );
    return {
      ...e,
      sourceHandle,
      targetHandle,
      label:
        isEdgeActive || showColumnLabels ? (meta?.columnPairLabel ?? e.label) : (meta?.cardinalityLabel ?? e.label),
      zIndex: isEdgeActive ? 40 : 20,
      style: {
        ...e.style,
        strokeWidth: isEdgeActive ? 2.6 : meta?.crossSource ? 2 : 1.75,
        opacity: connected ? 1 : 0.14,
      },
      labelBgStyle: {
        ...e.labelBgStyle,
        fillOpacity: connected ? 0.98 : 0.16,
      },
      labelStyle: {
        ...e.labelStyle,
        opacity: connected ? 1 : 0.16,
      },
    };
  });
}

export function buildErDiagramSvg(
  liveNodes: Node[],
  edges: Edge<EdgeMeta>[],
  direction: LayoutDirection
): string | null {
  if (liveNodes.length === 0) return null;
  const W = 288;
  const H = 220;
  let minX = Infinity;
  let minY = Infinity;
  let maxX = -Infinity;
  let maxY = -Infinity;
  for (const n of liveNodes) {
    minX = Math.min(minX, n.position.x);
    minY = Math.min(minY, n.position.y);
    maxX = Math.max(maxX, n.position.x + W);
    maxY = Math.max(maxY, n.position.y + H);
  }
  const pad = 48;
  const vbW = Math.max(400, maxX - minX + pad * 2);
  const vbH = Math.max(300, maxY - minY + pad * 2);
  const esc = (s: string) => s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
  const posById = new Map(liveNodes.map((n) => [n.id, n.position]));

  const svgEdges = edges
    .map((e) => {
      const p1 = posById.get(e.source);
      const p2 = posById.get(e.target);
      if (!p1 || !p2) return '';
      const x1 = direction === 'LR' ? p1.x + W : p1.x + W / 2;
      const y1 = direction === 'LR' ? p1.y + 80 : p1.y + H;
      const x2 = direction === 'LR' ? p2.x : p2.x + W / 2;
      const y2 = direction === 'LR' ? p2.y + 80 : p2.y;
      const mx = (x1 + x2) / 2;
      const my = (y1 + y2) / 2;
      const color = typeof e.style?.stroke === 'string' && e.style.stroke ? e.style.stroke : '#6366f1';
      const dash = e.style?.strokeDasharray ? `stroke-dasharray="${e.style.strokeDasharray}"` : '';
      return (
        `<path d="M ${x1} ${y1} C ${mx} ${y1}, ${mx} ${y2}, ${x2} ${y2}" fill="none" stroke="${color}" stroke-width="2" ${dash} marker-end="url(#arrow)" />` +
        (e.label
          ? `<rect x="${mx - 58}" y="${my - 11}" width="116" height="20" rx="5" fill="#ffffff" stroke="${color}" /><text x="${mx}" y="${my + 3}" text-anchor="middle" font-size="10" font-family="monospace" fill="#1e293b">${esc(String(e.label))}</text>`
          : '')
      );
    })
    .join('\n');

  const svgNodes = liveNodes
    .map((n) => {
      const d = n.data as TableNodeData;
      const cols = d.expanded ? d.table.columns : d.table.columns.slice(0, DEFAULT_VISIBLE_COLS);
      const cardH = 54 + cols.length * 22 + (!d.expanded && d.table.columns.length > DEFAULT_VISIBLE_COLS ? 20 : 0);
      const rows = cols
        .map(
          (c, i) =>
            `<text x="${n.position.x + 12}" y="${n.position.y + 68 + i * 22}" font-size="11" font-family="monospace" fill="#1e293b">${esc(c.name)}</text>` +
            `<text x="${n.position.x + W - 12}" y="${n.position.y + 68 + i * 22}" text-anchor="end" font-size="10" font-family="monospace" fill="#64748b">${esc(formatSqlType(c, { lowercase: true }))}</text>`
        )
        .join('');
      return (
        `<g><rect x="${n.position.x}" y="${n.position.y}" width="${W}" height="${cardH}" rx="10" fill="#ffffff" stroke="#d4d4d8" stroke-width="1.5" />` +
        `<rect x="${n.position.x}" y="${n.position.y}" width="${W}" height="46" rx="10" fill="#eef2ff" />` +
        `<text x="${n.position.x + 12}" y="${n.position.y + 18}" font-size="10" font-family="sans-serif" fill="#4f46e5">${esc(d.table.id.dataSource ?? d.table.id.schema ?? '')}</text>` +
        `<text x="${n.position.x + 12}" y="${n.position.y + 36}" font-size="13" font-weight="700" font-family="sans-serif" fill="#09090b">${esc(d.table.id.name)}</text>${rows}</g>`
      );
    })
    .join('\n');

  return `<svg xmlns="http://www.w3.org/2000/svg" viewBox="${minX - pad} ${minY - pad} ${vbW} ${vbH}" width="${vbW}" height="${vbH}" style="background:#fafafa"><defs><marker id="arrow" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse"><path d="M 0 0 L 10 5 L 0 10 z" fill="#6366f1"/></marker></defs>${svgEdges}${svgNodes}</svg>`;
}

export function downloadErDiagramSvg(
  workspace: string,
  liveNodes: Node[],
  edges: Edge<EdgeMeta>[],
  direction: LayoutDirection
): void {
  const svg = buildErDiagramSvg(liveNodes, edges, direction);
  if (!svg) return;
  const blob = new Blob([svg], { type: 'image/svg+xml;charset=utf-8' });
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = `${workspace}-er-diagram.svg`;
  a.click();
  URL.revokeObjectURL(url);
}
