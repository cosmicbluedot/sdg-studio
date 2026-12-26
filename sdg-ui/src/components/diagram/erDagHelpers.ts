import { type Edge, MarkerType, type Node, type NodeHandle, Position } from '@xyflow/react';
import { formatTableId, type TableConfig, type TableDef } from '../../types';
import {
  DEFAULT_VISIBLE_COLS,
  type EdgeMeta,
  ER_CARD_WIDTH,
  ER_COL_ROW_HEIGHT,
  ER_GROUP_HEADER_HEIGHT,
  ER_GROUP_PAD_X,
  ER_GROUP_PAD_Y,
  ER_HEADER_HEIGHT,
  ER_RULES_STRIP_HEIGHT,
  type LayoutDirection,
  resolveColumnHandle,
  summarizeEdgeCardinality,
} from './erGraphMetrics';

export function buildPrecomputedNodeHandles(
  table: TableDef,
  direction: LayoutDirection,
  expanded: boolean,
  hasRuleStrip: boolean,
  cardHeight: number
): NodeHandle[] {
  const headerY = ER_HEADER_HEIGHT / 2;
  const handles: NodeHandle[] = [
    { id: 'tbl:L', x: 0, y: headerY, position: Position.Left, type: 'source', width: 8, height: 8 },
    { id: 'tbl:L', x: 0, y: headerY, position: Position.Left, type: 'target', width: 8, height: 8 },
    { id: 'tbl:R', x: ER_CARD_WIDTH - 8, y: headerY, position: Position.Right, type: 'source', width: 8, height: 8 },
    { id: 'tbl:R', x: ER_CARD_WIDTH - 8, y: headerY, position: Position.Right, type: 'target', width: 8, height: 8 },
  ];
  if (direction === 'TD') {
    const midX = ER_CARD_WIDTH / 2;
    handles.push(
      { id: 'tbl:T', x: midX, y: 0, position: Position.Top, type: 'source', width: 8, height: 8 },
      { id: 'tbl:T', x: midX, y: 0, position: Position.Top, type: 'target', width: 8, height: 8 },
      { id: 'tbl:B', x: midX, y: cardHeight - 8, position: Position.Bottom, type: 'source', width: 8, height: 8 },
      { id: 'tbl:B', x: midX, y: cardHeight - 8, position: Position.Bottom, type: 'target', width: 8, height: 8 }
    );
  }
  const offset = ER_HEADER_HEIGHT + (hasRuleStrip ? ER_RULES_STRIP_HEIGHT : 0);
  const visibleCount = expanded ? table.columns.length : Math.min(table.columns.length, DEFAULT_VISIBLE_COLS);
  for (let i = 0; i < visibleCount; i++) {
    const col = table.columns[i];
    const y = offset + i * ER_COL_ROW_HEIGHT + ER_COL_ROW_HEIGHT / 2;
    handles.push(
      { id: `col:${col.name}:L`, x: 0, y, position: Position.Left, type: 'source', width: 8, height: 8 },
      { id: `col:${col.name}:L`, x: 0, y, position: Position.Left, type: 'target', width: 8, height: 8 },
      {
        id: `col:${col.name}:R`,
        x: ER_CARD_WIDTH - 8,
        y,
        position: Position.Right,
        type: 'source',
        width: 8,
        height: 8,
      },
      {
        id: `col:${col.name}:R`,
        x: ER_CARD_WIDTH - 8,
        y,
        position: Position.Right,
        type: 'target',
        width: 8,
        height: 8,
      }
    );
  }
  return handles;
}

function medianOf(values: number[]): number {
  if (values.length === 0) return 0;
  const sorted = values.slice().sort((a, b) => a - b);
  const mid = sorted.length >> 1;
  return sorted.length % 2 === 1 ? sorted[mid] : (sorted[mid - 1] + sorted[mid]) / 2;
}

export function assignRanksWithSinkPull(
  memberIds: string[],
  parentsMap: Map<string, string[]>,
  childrenMap: Map<string, string[]>,
  deferredEdges: Set<string>
): Map<string, number> {
  const memberSet = new Set(memberIds);
  const rank = new Map<string, number>();
  const visiting = new Set<string>();
  const dfsDepth = (id: string): number => {
    const cached = rank.get(id);
    if (cached !== undefined) return cached;
    if (visiting.has(id)) return 0;
    visiting.add(id);
    let maxP = -1;
    for (const p of parentsMap.get(id) ?? []) {
      if (!memberSet.has(p) || p === id || deferredEdges.has(`${id}->${p}`)) continue;
      maxP = Math.max(maxP, dfsDepth(p));
    }
    visiting.delete(id);
    const d = maxP + 1;
    rank.set(id, d);
    return d;
  };
  for (const id of memberIds) dfsDepth(id);
  let maxRank = 0;
  for (const r of rank.values()) if (r > maxRank) maxRank = r;
  for (let r = maxRank - 1; r >= 0; r--) {
    for (const id of memberIds) {
      if (rank.get(id) !== r) continue;
      let minChild = Infinity;
      for (const c of childrenMap.get(id) ?? []) {
        if (!memberSet.has(c) || c === id || deferredEdges.has(`${c}->${id}`)) continue;
        const cr = rank.get(c);
        if (cr !== undefined && cr > r) minChild = Math.min(minChild, cr);
      }
      if (Number.isFinite(minChild) && minChild - 1 > r) rank.set(id, minChild - 1);
    }
  }
  return rank;
}

export function orderRanksByMedian(
  byRank: Map<number, string[]>,
  parentsMap: Map<string, string[]>,
  childrenMap: Map<string, string[]>,
  sweeps: number
): void {
  const rankKeys = Array.from(byRank.keys()).sort((a, b) => a - b);
  const slot = new Map<string, number>();
  for (const rk of rankKeys) {
    byRank.get(rk)!.forEach((id, i) => {
      slot.set(id, i);
    });
  }
  for (let pass = 0; pass < sweeps; pass++) {
    const forward = pass % 2 === 0;
    const iter = forward ? rankKeys : rankKeys.slice().reverse();
    for (const rk of iter) {
      const list = byRank.get(rk)!;
      if (list.length <= 1) continue;
      const scores = new Map<string, number>();
      for (let i = 0; i < list.length; i++) {
        const id = list[i];
        const adj = forward ? (parentsMap.get(id) ?? []) : (childrenMap.get(id) ?? []);
        const positions = adj.map((a) => slot.get(a)).filter((v): v is number => v !== undefined);
        scores.set(id, positions.length > 0 ? medianOf(positions) : i);
      }
      list.sort((a, b) => (scores.get(a) ?? 0) - (scores.get(b) ?? 0));
      list.forEach((id, i) => {
        slot.set(id, i);
      });
    }
  }
}

export function layoutGroupInternals(
  memberIds: string[],
  ranks: Map<number, string[]>,
  heights: Map<string, number>,
  direction: LayoutDirection,
  wrapRanks: boolean
): { localPos: Map<string, { x: number; y: number }>; width: number; height: number } {
  const localPos = new Map<string, { x: number; y: number }>();
  const rankKeys = Array.from(ranks.keys()).sort((a, b) => a - b);
  const rMax = wrapRanks ? Math.min(8, Math.max(4, Math.ceil(Math.sqrt(memberIds.length * 1.25)))) : Infinity;
  if (direction === 'TD') {
    const xPitch = ER_CARD_WIDTH + 56;
    let curY = ER_GROUP_HEADER_HEIGHT + ER_GROUP_PAD_Y;
    let maxW = ER_CARD_WIDTH;
    for (const rk of rankKeys) {
      const list = ranks.get(rk)!;
      const chunkCount = wrapRanks ? Math.ceil(list.length / rMax) : 1;
      for (let chunk = 0; chunk < chunkCount; chunk++) {
        const slice = list.slice(chunk * rMax, (chunk + 1) * rMax);
        maxW = Math.max(maxW, slice.length * ER_CARD_WIDTH + Math.max(0, slice.length - 1) * 56);
        let rowH = 140;
        slice.forEach((id, idx) => {
          localPos.set(id, { x: ER_GROUP_PAD_X + idx * xPitch, y: curY });
          rowH = Math.max(rowH, heights.get(id) ?? 180);
        });
        curY += rowH + 76;
      }
    }
    return { localPos, width: maxW + ER_GROUP_PAD_X * 2, height: curY - 76 + ER_GROUP_PAD_Y };
  }
  const subColPitch = ER_CARD_WIDTH + 44;
  let curX = ER_GROUP_PAD_X;
  let maxH = 160;
  for (const rk of rankKeys) {
    const list = ranks.get(rk)!;
    const numSubCols = wrapRanks ? Math.max(1, Math.ceil(list.length / rMax)) : 1;
    const perSubCol = Math.ceil(list.length / numSubCols);
    for (let sc = 0; sc < numSubCols; sc++) {
      let curY = ER_GROUP_HEADER_HEIGHT + ER_GROUP_PAD_Y;
      for (const id of list.slice(sc * perSubCol, (sc + 1) * perSubCol)) {
        localPos.set(id, { x: curX, y: curY });
        curY += (heights.get(id) ?? 180) + 34;
      }
      maxH = Math.max(maxH, curY - 34 + ER_GROUP_PAD_Y);
      curX += subColPitch;
    }
    curX += 48;
  }
  return { localPos, width: Math.max(ER_CARD_WIDTH + ER_GROUP_PAD_X * 2, curX - 92 + ER_GROUP_PAD_X), height: maxH };
}

export function layoutStandaloneTray(
  memberIds: string[],
  heights: Map<string, number>
): { localPos: Map<string, { x: number; y: number }>; width: number; height: number } {
  const localPos = new Map<string, { x: number; y: number }>();
  const cols = Math.min(8, Math.max(3, Math.ceil(Math.sqrt(memberIds.length * 1.8))));
  let curY = ER_GROUP_HEADER_HEIGHT + ER_GROUP_PAD_Y;
  for (let i = 0; i < memberIds.length; i += cols) {
    const slice = memberIds.slice(i, i + cols);
    let rowH = 120;
    slice.forEach((id, cIdx) => {
      localPos.set(id, { x: ER_GROUP_PAD_X + cIdx * (ER_CARD_WIDTH + 28), y: curY });
      rowH = Math.max(rowH, heights.get(id) ?? 140);
    });
    curY += rowH + 24;
  }
  const actualCols = Math.min(cols, memberIds.length);
  return {
    localPos,
    width: actualCols * ER_CARD_WIDTH + Math.max(0, actualCols - 1) * 28 + ER_GROUP_PAD_X * 2,
    height: curY - 24 + ER_GROUP_PAD_Y,
  };
}

export function packGroupsSkyline(
  groups: Array<{ key: string; width: number; height: number }>
): Map<string, { x: number; y: number }> {
  const GAP = 72;
  const positions = new Map<string, { x: number; y: number }>();
  const totalArea = groups.reduce((acc, g) => acc + (g.width + GAP) * (g.height + GAP), 0);
  const targetWidth = Math.max(1800, Math.sqrt(totalArea * 1.6));
  let curX = 40;
  let curY = 40;
  let shelfH = 0;
  for (const g of groups) {
    if (curX > 40 && curX + g.width > targetWidth + 40) {
      curX = 40;
      curY += shelfH + GAP;
      shelfH = 0;
    }
    positions.set(g.key, { x: curX, y: curY });
    curX += g.width + GAP;
    shelfH = Math.max(shelfH, g.height);
  }
  return positions;
}

export function resolveHandlePoint(
  node: Node | undefined,
  handleId: string,
  fallbackSide: 'L' | 'R' | 'T' | 'B'
): { x: number; y: number } {
  if (!node) return { x: 0, y: 0 };
  const h = node.handles?.find((item) => item.id === handleId);
  if (h) return { x: node.position.x + h.x + 4, y: node.position.y + h.y };
  const w = node.width ?? ER_CARD_WIDTH;
  const height = node.height ?? 160;
  if (fallbackSide === 'L') return { x: node.position.x, y: node.position.y + 28 };
  if (fallbackSide === 'R') return { x: node.position.x + w, y: node.position.y + 28 };
  if (fallbackSide === 'T') return { x: node.position.x + w / 2, y: node.position.y };
  return { x: node.position.x + w / 2, y: node.position.y + height };
}

export function buildDagEdges(params: {
  tables: TableDef[];
  visibleTableIdSet: Set<string>;
  tableById: Map<string, TableDef>;
  tableConfigById: Map<string, TableConfig | undefined>;
  groupKeyByTable: Map<string, string>;
  collapsedGroups: Set<string>;
  useCompound: boolean;
  starHubIds: Set<string>;
  expandedHubWires: Set<string>;
  expandedSet: Set<string>;
  showColumnLabels: boolean;
  isDark: boolean;
  nodeById: Map<string, Node>;
}): Edge<EdgeMeta>[] {
  const {
    tables,
    visibleTableIdSet,
    tableById,
    tableConfigById,
    groupKeyByTable,
    collapsedGroups,
    useCompound,
    starHubIds,
    expandedHubWires,
    expandedSet,
    showColumnLabels,
    isDark,
    nodeById,
  } = params;
  const builtEdges: Edge<EdgeMeta>[] = [];
  const metaCounts = new Map<string, { source: string; target: string; count: number; crossSource: boolean }>();
  for (const t of tables) {
    const childFq = formatTableId(t.id);
    const childCfg = tableConfigById.get(childFq);
    const childGroup = groupKeyByTable.get(childFq);
    const childCollapsed = childGroup != null && collapsedGroups.has(childGroup);
    for (const fk of t.foreignKeys) {
      const parentFq = formatTableId(fk.targetTable);
      if (!visibleTableIdSet.has(parentFq)) continue;
      const parentGroup = groupKeyByTable.get(parentFq);
      const parentCollapsed = parentGroup != null && collapsedGroups.has(parentGroup);
      const crossSource = fk.sourceTable.dataSource !== fk.targetTable.dataSource || fk.logical;
      if (useCompound && (childCollapsed || parentCollapsed)) {
        const srcKey = parentCollapsed ? parentGroup! : parentFq;
        const tgtKey = childCollapsed ? childGroup! : childFq;
        if (srcKey === tgtKey) continue;
        const mKey = `${srcKey}->${tgtKey}`;
        const existing = metaCounts.get(mKey);
        if (existing) {
          existing.count++;
          if (crossSource) existing.crossSource = true;
        } else metaCounts.set(mKey, { source: srcKey, target: tgtKey, count: 1, crossSource });
        continue;
      }
      const isSelf = parentFq === childFq;
      const parentCol = fk.targetColumns[0];
      const childCol = fk.sourceColumns[0];
      const sourceHandle = resolveColumnHandle(tableById.get(parentFq), parentCol, 'R', expandedSet.has(parentFq));
      const targetHandle = resolveColumnHandle(t, childCol, isSelf ? 'R' : 'L', expandedSet.has(childFq));
      const cardinalityLabel = summarizeEdgeCardinality(t, childCfg, fk, isSelf);
      const columnPairLabel =
        fk.targetColumns.join(', ') === fk.sourceColumns.join(', ')
          ? `${fk.sourceColumns.join(', ')}${crossSource ? ' (mapped)' : ''}`
          : `${fk.targetColumns.join(', ')} → ${fk.sourceColumns.join(', ')}${crossSource ? ' (mapped)' : ''}`;
      const srcPt = resolveHandlePoint(nodeById.get(parentFq), sourceHandle, 'R');
      const tgtPt = resolveHandlePoint(nodeById.get(childFq), targetHandle, isSelf ? 'R' : 'L');
      const isHubEdge = starHubIds.has(parentFq);
      const isSuppressedHubEdge = isHubEdge && !expandedHubWires.has(parentFq);
      const color = crossSource ? '#10b981' : '#6366f1';
      builtEdges.push({
        id: `${childFq}->${parentFq}:${fk.name}`,
        source: parentFq,
        target: childFq,
        sourceHandle,
        targetHandle,
        data: {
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
          skewLabel: childCfg?.fkDistribution === 'ZIPF' ? '80/20 Skew (Zipf)' : 'Uniform',
          isHubEdge,
          isSuppressedHubEdge,
          sourceX: srcPt.x,
          sourceY: srcPt.y,
          targetX: tgtPt.x,
          targetY: tgtPt.y,
        },
        type: 'smoothstep',
        ...({ pathOptions: { offset: isSelf ? 48 : 26, borderRadius: 12 } } as Partial<Edge<EdgeMeta>>),
        label: showColumnLabels ? columnPairLabel : cardinalityLabel,
        animated: crossSource,
        zIndex: 20,
        markerEnd: { type: MarkerType.ArrowClosed, color },
        style: crossSource
          ? { strokeWidth: 2, strokeDasharray: '6 4', stroke: color, cursor: 'pointer' }
          : { strokeWidth: 1.75, stroke: color, cursor: 'pointer' },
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
          stroke: crossSource ? color : isDark ? '#2e323d' : '#d4d4d8',
          strokeWidth: 1,
        },
        labelBgPadding: [6, 3] as [number, number],
        labelBgBorderRadius: 6,
      });
    }
  }
  for (const [mKey, info] of metaCounts.entries()) {
    const srcPt = resolveHandlePoint(nodeById.get(info.source), 'tbl:R', 'R');
    const tgtPt = resolveHandlePoint(nodeById.get(info.target), 'tbl:L', 'L');
    const lbl = `${info.count} FK${info.count === 1 ? '' : 's'}`;
    const color = info.crossSource ? '#10b981' : '#6366f1';
    builtEdges.push({
      id: `meta:${mKey}`,
      source: info.source,
      target: info.target,
      sourceHandle: 'tbl:R',
      targetHandle: 'tbl:L',
      type: 'smoothstep',
      label: lbl,
      zIndex: 15,
      markerEnd: { type: MarkerType.ArrowClosed, color },
      style: { strokeWidth: 2, stroke: color, strokeDasharray: info.crossSource ? '6 4' : undefined },
      data: {
        fkName: lbl,
        parentTable: info.source,
        childTable: info.target,
        parentCols: [],
        childCols: [],
        crossSource: info.crossSource,
        isSelf: false,
        cardinalityLabel: lbl,
        columnPairLabel: lbl,
        skewLabel: 'Aggregated',
        isMetaEdge: true,
        sourceX: srcPt.x,
        sourceY: srcPt.y,
        targetX: tgtPt.x,
        targetY: tgtPt.y,
      },
    });
  }
  return builtEdges;
}
