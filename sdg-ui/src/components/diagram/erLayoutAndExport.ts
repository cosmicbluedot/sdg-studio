import { type Edge, MarkerType, type Node } from '@xyflow/react';
import { formatTableId, type TableDef } from '../../types';
import { dataSourceColor } from '../sources/sourceHelpers';
import {
  type ComputeHierarchicalLayoutParams,
  collectRuleChips,
  computeHierarchyLevels,
  type EdgeHighlightParams,
  type EdgeMeta,
  estimateCardHeight,
  type NodeHighlightParams,
  resolveColumnHandle,
  resolveTableConfig,
  summarizeEdgeCardinality,
  type TableNodeData,
} from './erGraphMetrics';

export {
  type ComputeHierarchicalLayoutParams,
  collectRuleChips,
  computeHierarchyLevels,
  computeTableGraphMaps,
  DEFAULT_VISIBLE_COLS,
  ER_CARD_WIDTH,
  type EdgeHighlightParams,
  type EdgeMeta,
  estimateCardHeight,
  formatDataSourceBadge,
  type LayoutDirection,
  type NodeHighlightParams,
  parseColFromHandle,
  resolveColumnHandle,
  resolveTableConfig,
  summarizeEdgeCardinality,
  type TableNodeData,
} from './erGraphMetrics';
export { buildErDiagramSvg, downloadErDiagramSvg } from './erSvgExport';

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
