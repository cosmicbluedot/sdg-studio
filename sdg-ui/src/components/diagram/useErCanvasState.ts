import { type KeyboardEvent as ReactKeyboardEvent, useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { formatTableId, type ProjectConfig, type TableDef } from '../../types';
import { buildVisibleEdgeMetas } from './ErRelationshipsTable';
import type { EdgeMeta } from './erLayoutAndExport';

export function useErCanvasInteractions() {
  const [viewMode, setViewMode] = useState<'graph' | 'table'>('graph');
  const [direction, setDirection] = useState<'LR' | 'TD'>('LR');
  const [showRulesOverlay, setShowRulesOverlay] = useState(true);
  const [showColumnLabels, setShowColumnLabels] = useState(false);
  const [expandedTables, setExpandedTables] = useState<Set<string>>(() => new Set());
  const [collapsedGroups, setCollapsedGroups] = useState<Set<string>>(() => new Set());
  const [expandedHubWires, setExpandedHubWires] = useState<Set<string>>(() => new Set());
  const [lineageCone, setLineageCone] = useState<{ anchorId: string; hops: 1 | 2 } | null>(null);
  const [backTrailId, setBackTrailId] = useState<string | null>(null);

  const toggleExpandTable = useCallback((nodeId: string) => {
    setExpandedTables((prev) => {
      const next = new Set(prev);
      if (next.has(nodeId)) next.delete(nodeId);
      else next.add(nodeId);
      return next;
    });
  }, []);

  const toggleGroup = useCallback((groupKey: string) => {
    setCollapsedGroups((prev) => {
      const next = new Set(prev);
      if (next.has(groupKey)) next.delete(groupKey);
      else next.add(groupKey);
      return next;
    });
  }, []);

  const toggleHubWires = useCallback((hubId: string) => {
    setExpandedHubWires((prev) => {
      const next = new Set(prev);
      if (next.has(hubId)) next.delete(hubId);
      else next.add(hubId);
      return next;
    });
  }, []);

  const resetViewState = useCallback(() => {
    setLineageCone(null);
    setCollapsedGroups(new Set());
    setExpandedHubWires(new Set());
    setBackTrailId(null);
  }, []);

  return {
    viewMode,
    setViewMode,
    direction,
    setDirection,
    showRulesOverlay,
    setShowRulesOverlay,
    showColumnLabels,
    setShowColumnLabels,
    expandedTables,
    collapsedGroups,
    setCollapsedGroups,
    expandedHubWires,
    lineageCone,
    setLineageCone,
    backTrailId,
    setBackTrailId,
    toggleExpandTable,
    toggleGroup,
    toggleHubWires,
    resetViewState,
  };
}

export function computeUnionBounds(
  boundsMap: Map<string, { x: number; y: number; width: number; height: number }>
): { x: number; y: number; width: number; height: number } | null {
  let minX = Infinity;
  let minY = Infinity;
  let maxX = -Infinity;
  let maxY = -Infinity;
  for (const b of boundsMap.values()) {
    minX = Math.min(minX, b.x);
    minY = Math.min(minY, b.y);
    maxX = Math.max(maxX, b.x + b.width);
    maxY = Math.max(maxY, b.y + b.height);
  }
  if (!Number.isFinite(minX)) return null;
  return { x: minX, y: minY, width: Math.max(400, maxX - minX), height: Math.max(300, maxY - minY) };
}

export function useErSpotlightShortcut(
  inputRef: { current: HTMLInputElement | null },
  actions?: { onFitAll?: () => void; onToggleCone?: () => void }
) {
  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      const target = e.target as HTMLElement | null;
      const inInput = target && ['INPUT', 'TEXTAREA', 'SELECT'].includes(target.tagName);
      const inDialog = Boolean(target?.closest?.('[role="dialog"]'));
      if (e.key === 'f' && (e.metaKey || e.ctrlKey)) {
        if (inputRef.current) {
          e.preventDefault();
          inputRef.current.focus();
        }
        return;
      }
      if (inInput || inDialog) return;
      if (e.key === '/') {
        if (inputRef.current) {
          e.preventDefault();
          inputRef.current.focus();
        }
      } else if (e.key === '0' && !e.metaKey && !e.ctrlKey && !e.altKey) {
        if (actions?.onFitAll) {
          e.preventDefault();
          actions.onFitAll();
        }
      } else if ((e.key === 'f' || e.key === 'F') && !e.metaKey && !e.ctrlKey && !e.altKey) {
        if (actions?.onToggleCone) {
          e.preventDefault();
          actions.onToggleCone();
        }
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [inputRef, actions?.onFitAll, actions?.onToggleCone]);
}

export function useErCanvasKeyboardNav({
  tables,
  config,
  visibleTableIdSet,
  neighborsByTable,
  tableById,
  onInspectTable,
  onInspectEdge,
}: {
  tables: TableDef[];
  config: ProjectConfig;
  visibleTableIdSet: ReadonlySet<string>;
  neighborsByTable: Map<string, Set<string>>;
  tableById: Map<string, TableDef>;
  onInspectTable: (tableId: string) => void;
  onInspectEdge: (meta: EdgeMeta) => void;
}) {
  const [focusedNodeId, setFocusedNodeId] = useState<string | null>(null);
  const [activeCycleEdge, setActiveCycleEdge] = useState<EdgeMeta | null>(null);
  const [liveAnnouncement, setLiveAnnouncement] = useState('');
  const edgeCycleIdxRef = useRef(-1);

  const visibleTableIds = useMemo(
    () => tables.map((t) => formatTableId(t.id)).filter((id) => visibleTableIdSet.has(id)),
    [tables, visibleTableIdSet]
  );

  const visibleEdges = useMemo(
    () => buildVisibleEdgeMetas(tables, config, visibleTableIdSet),
    [tables, config, visibleTableIdSet]
  );

  useEffect(() => {
    if (focusedNodeId && !visibleTableIdSet.has(focusedNodeId)) {
      setFocusedNodeId(null);
      setActiveCycleEdge(null);
      edgeCycleIdxRef.current = -1;
    }
  }, [focusedNodeId, visibleTableIdSet]);

  const handleCanvasKeyDown = useCallback(
    (e: ReactKeyboardEvent<HTMLElement>) => {
      const target = e.target as HTMLElement | null;
      if (target && ['INPUT', 'TEXTAREA', 'SELECT'].includes(target.tagName)) return;
      if (target?.closest?.('[role="dialog"]')) return;
      if (e.metaKey || e.ctrlKey || e.altKey || visibleTableIds.length === 0) return;

      if (e.key === 'ArrowRight' || e.key === 'ArrowDown' || e.key === 'ArrowLeft' || e.key === 'ArrowUp') {
        e.preventDefault();
        const cur = focusedNodeId && visibleTableIdSet.has(focusedNodeId) ? focusedNodeId : null;
        let nextId: string;
        if (!cur) {
          nextId = visibleTableIds[0];
        } else {
          const connected = Array.from(neighborsByTable.get(cur) ?? []).filter(
            (id) => id !== cur && visibleTableIdSet.has(id)
          );
          if ((e.key === 'ArrowRight' || e.key === 'ArrowLeft') && connected.length > 0) {
            const cIdx = connected.indexOf(cur);
            nextId =
              e.key === 'ArrowRight' ? connected[(cIdx + 1) % connected.length] : connected[connected.length - 1];
          } else {
            const idx = visibleTableIds.indexOf(cur);
            const delta = e.key === 'ArrowRight' || e.key === 'ArrowDown' ? 1 : -1;
            nextId = visibleTableIds[(idx + delta + visibleTableIds.length) % visibleTableIds.length];
          }
        }
        setFocusedNodeId(nextId);
        setActiveCycleEdge(null);
        edgeCycleIdxRef.current = -1;
        const tbl = tableById.get(nextId);
        const label = tbl
          ? `${tbl.id.name} (${tbl.columns.length} columns, ${tbl.foreignKeys.length} foreign keys)`
          : nextId;
        setLiveAnnouncement(`Focused table ${label}`);
        return;
      }

      if (e.key === 'e' || e.key === 'E') {
        e.preventDefault();
        const cur = focusedNodeId && visibleTableIdSet.has(focusedNodeId) ? focusedNodeId : visibleTableIds[0];
        setFocusedNodeId(cur);
        const incident = visibleEdges.filter((edge) => edge.parentTable === cur || edge.childTable === cur);
        if (incident.length === 0) {
          setActiveCycleEdge(null);
          edgeCycleIdxRef.current = -1;
          setLiveAnnouncement(`No foreign key relationships on ${tableById.get(cur)?.id.name ?? cur}`);
          return;
        }
        const nextIdx = (edgeCycleIdxRef.current + 1) % incident.length;
        edgeCycleIdxRef.current = nextIdx;
        const edge = incident[nextIdx];
        setActiveCycleEdge(edge);
        setLiveAnnouncement(
          `Relationship ${nextIdx + 1} of ${incident.length}: ${edge.childTable}.${edge.childCols.join(', ')} references ${edge.parentTable}.${edge.parentCols.join(', ')} (${edge.cardinalityLabel})`
        );
        return;
      }

      if (e.key === 'Enter') {
        if (activeCycleEdge) {
          e.preventDefault();
          onInspectEdge(activeCycleEdge);
          return;
        }
        const cur = focusedNodeId && visibleTableIdSet.has(focusedNodeId) ? focusedNodeId : null;
        if (cur) {
          e.preventDefault();
          onInspectTable(cur);
        }
      } else if (e.key === 'Escape' && activeCycleEdge) {
        setActiveCycleEdge(null);
        edgeCycleIdxRef.current = -1;
      }
    },
    [
      visibleTableIds,
      visibleTableIdSet,
      focusedNodeId,
      neighborsByTable,
      tableById,
      visibleEdges,
      activeCycleEdge,
      onInspectEdge,
      onInspectTable,
    ]
  );

  return {
    focusedNodeId,
    setFocusedNodeId,
    activeCycleEdge,
    liveAnnouncement,
    handleCanvasKeyDown,
  };
}

export function applyErCanvasHover(
  wrap: HTMLDivElement | null,
  activeHoverRef: { current: string | null },
  neighborsByTable: Map<string, Set<string>>,
  nodeId: string | null
) {
  if (!wrap) return;
  const prev = activeHoverRef.current;
  if (prev) {
    for (const nb of neighborsByTable.get(prev) ?? [prev]) {
      wrap.querySelector(`[data-node-id="${CSS.escape(nb)}"]`)?.classList.remove('sdg-er-node--active');
    }
  }
  activeHoverRef.current = nodeId;
  if (nodeId) {
    wrap.setAttribute('data-has-hover', 'true');
    for (const nb of neighborsByTable.get(nodeId) ?? [nodeId]) {
      wrap.querySelector(`[data-node-id="${CSS.escape(nb)}"]`)?.classList.add('sdg-er-node--active');
    }
  } else {
    wrap.removeAttribute('data-has-hover');
  }
}

export function nextErZoomTier(current: 'macro' | 'keys' | 'full', zoom: number): 'macro' | 'keys' | 'full' {
  if (current === 'macro') return zoom >= 0.49 ? (zoom >= 0.89 ? 'full' : 'keys') : 'macro';
  if (current === 'keys') return zoom < 0.41 ? 'macro' : zoom >= 0.89 ? 'full' : 'keys';
  return zoom < 0.81 ? (zoom < 0.41 ? 'macro' : 'keys') : 'full';
}

export function useErAutoCollapseLargeSchema({
  workspace,
  scopeFilter,
  visibleTableCount,
  groupKeys,
  setCollapsedGroups,
}: {
  workspace: string;
  scopeFilter: string;
  visibleTableCount: number;
  groupKeys: string[];
  setCollapsedGroups: (next: Set<string>) => void;
}) {
  const autoCollapseScopeRef = useRef<string | null>(null);
  useEffect(() => {
    const scopeKey = `${workspace}::${scopeFilter}`;
    if (visibleTableCount > 150 && groupKeys.length > 0) {
      if (autoCollapseScopeRef.current !== scopeKey) {
        autoCollapseScopeRef.current = scopeKey;
        setCollapsedGroups(new Set(groupKeys));
      }
    } else if (visibleTableCount <= 150) {
      autoCollapseScopeRef.current = scopeKey;
    }
  }, [workspace, scopeFilter, visibleTableCount, groupKeys, setCollapsedGroups]);
  return () => {
    autoCollapseScopeRef.current = null;
  };
}

export function computeIncomingRelationships(tables: TableDef[], inspectTableId: string | null) {
  if (!inspectTableId) return [];
  return tables.flatMap((t) =>
    t.foreignKeys
      .filter((fk) => formatTableId(fk.targetTable) === inspectTableId)
      .map((fk) => ({ child: formatTableId(t.id), fk }))
  );
}

export function createErCanvasEdgePointerHandlers<TMeta extends { isMetaEdge?: boolean }>({
  useCanvasEdges,
  screenToFlowPosition,
  edgesCanvasRef,
  viewportRef,
  setHoveredEdgeId,
  setHoveredEdgeMeta,
  setInspectTableId,
  setInspectEdgeMeta,
}: {
  useCanvasEdges: boolean;
  screenToFlowPosition: (pos: { x: number; y: number }) => { x: number; y: number };
  edgesCanvasRef: {
    current: { hitTest: (x: number, y: number, zoom: number) => { id: string; data?: TMeta } | null } | null;
  };
  viewportRef: { current: { zoom: number } };
  setHoveredEdgeId: (id: string | null) => void;
  setHoveredEdgeMeta: (meta: TMeta | null) => void;
  setInspectTableId: (id: string | null) => void;
  setInspectEdgeMeta: (meta: TMeta | null) => void;
}) {
  if (!useCanvasEdges) return {};
  return {
    onPointerMove: (e: React.PointerEvent<HTMLElement>) => {
      if ((e.target as HTMLElement).closest('.sdg-er-node, .sdg-er-schema-frame-head, .sdg-er-schema-super')) return;
      const world = screenToFlowPosition({ x: e.clientX, y: e.clientY });
      const hit = edgesCanvasRef.current?.hitTest(world.x, world.y, viewportRef.current.zoom) ?? null;
      setHoveredEdgeId(hit?.id ?? null);
      setHoveredEdgeMeta(hit?.data ?? null);
    },
    onClick: (e: React.MouseEvent<HTMLElement>) => {
      if (
        (e.target as HTMLElement).closest(
          '.sdg-er-node, .sdg-er-schema-frame-head, .sdg-er-schema-super, .sdg-er-hud-bar'
        )
      ) {
        return;
      }
      const world = screenToFlowPosition({ x: e.clientX, y: e.clientY });
      const hit = edgesCanvasRef.current?.hitTest(world.x, world.y, viewportRef.current.zoom) ?? null;
      if (hit?.data && !hit.data.isMetaEdge) {
        setInspectTableId(null);
        setInspectEdgeMeta(hit.data);
      }
    },
  };
}
