import { type Edge, type Node, useEdgesState, useNodesState } from '@xyflow/react';
import { useEffect, useMemo, useRef, useState } from 'react';
import type { ProjectConfig, ProjectScopeFilter, SchemaResponse, TableDef } from '../../types';
import { computeCompoundErDagLayout, type ErAnyNodeData } from './erDagLayoutEngine';
import type { TableNodeData } from './erGraphMetrics';
import { applyEdgeHighlightState, type EdgeMeta } from './erLayoutAndExport';
import type { useErCanvasInteractions } from './useErCanvasState';

interface UseErDiagramLayoutParams {
  schema: SchemaResponse;
  config: ProjectConfig;
  view: ReturnType<typeof useErCanvasInteractions>;
  scopeFilter: ProjectScopeFilter;
  visibleTableIdSet: Set<string>;
  visibleTableCount: number;
  selectedTable: string | null;
  inspectTableId: string | null;
  isMultiDs: boolean;
  dsIndexMap: Map<string, number>;
  isDark: boolean;
  connectedColsByTable: Map<string, Set<string>>;
  tableById: Map<string, TableDef>;
  canEdit: boolean;
  useCanvasEdges: boolean;
  hoveredNodeId: string | null;
  hoveredEdgeId: string | null;
  inspectEdgeMeta: EdgeMeta | null;
  handleFitGroup: (groupKey: string) => void;
  handlePortalJump: (fromId: string, targetHubId: string) => void;
  handleColumnClick: (nodeId: string, colName: string) => void;
  fitView: (opts?: { padding?: number; maxZoom?: number; duration?: number }) => void;
  animMs: (ms: number) => number;
}

export function useErDiagramLayout(params: UseErDiagramLayoutParams) {
  const {
    schema,
    view,
    scopeFilter,
    visibleTableIdSet,
    selectedTable,
    inspectTableId,
    isDark,
    useCanvasEdges,
    hoveredNodeId,
    hoveredEdgeId,
    inspectEdgeMeta,
    tableById,
  } = params;

  const [nodes, setNodes, onNodesChange] = useNodesState<Node<ErAnyNodeData>>([]);
  const [edges, setEdges, onEdgesChange] = useEdgesState<Edge<EdgeMeta>>([]);
  const [groupKeys, setGroupKeys] = useState<string[]>([]);
  const groupBoundsRef = useRef(new Map<string, { x: number; y: number; width: number; height: number }>());

  const layoutSig = useMemo(
    () =>
      `${schema.workspace}|${view.direction}|${scopeFilter}|${view.lineageCone ? `${view.lineageCone.anchorId}:${view.lineageCone.hops}` : ''}|${Array.from(view.collapsedGroups).sort().join(',')}|${Array.from(view.expandedHubWires).sort().join(',')}|${Array.from(view.expandedTables).sort().join(',')}|${Array.from(visibleTableIdSet).join(',')}|${isDark}|${view.showRulesOverlay}`,
    [
      schema.workspace,
      view.direction,
      scopeFilter,
      view.lineageCone,
      view.collapsedGroups,
      view.expandedHubWires,
      view.expandedTables,
      visibleTableIdSet,
      isDark,
      view.showRulesOverlay,
    ]
  );

  const inputsRef = useRef(params);
  inputsRef.current = params;

  useEffect(() => {
    void layoutSig;
    const inp = inputsRef.current;
    const res = computeCompoundErDagLayout({
      schema: inp.schema,
      config: inp.config,
      direction: inp.view.direction,
      expandedSet: inp.view.expandedTables,
      visibleTableIdSet: inp.visibleTableIdSet,
      selectedTable: inp.selectedTable,
      inspectTableId: inp.inspectTableId,
      isMultiDs: inp.isMultiDs,
      dsIndexMap: inp.dsIndexMap,
      isDark: inp.isDark,
      connectedColsByTable: inp.connectedColsByTable,
      tableById: inp.tableById,
      showRulesOverlay: inp.view.showRulesOverlay,
      showColumnLabels: inp.view.showColumnLabels,
      canEdit: inp.canEdit,
      enableCompoundFrames: inp.visibleTableCount > 16 && inp.view.lineageCone == null,
      collapsedGroups: inp.view.collapsedGroups,
      expandedHubWires: inp.view.expandedHubWires,
      onToggleGroup: inp.view.toggleGroup,
      onFitGroup: inp.handleFitGroup,
      onToggleHubWires: inp.view.toggleHubWires,
      onPortalJump: inp.handlePortalJump,
      onToggleExpand: inp.view.toggleExpandTable,
      onColumnClick: inp.handleColumnClick,
    });
    groupBoundsRef.current = res.groupBoundsByKey;
    setGroupKeys(res.groupKeys);
    setNodes(res.builtNodes);
    setEdges(res.builtEdges);
    const timer = window.setTimeout(() => inp.fitView({ padding: 0.08, maxZoom: 1.25, duration: inp.animMs(220) }), 70);
    return () => window.clearTimeout(timer);
  }, [layoutSig, setNodes, setEdges]);

  useEffect(() => {
    setNodes((prev) => {
      let changed = false;
      const next = prev.map((n) => {
        if (n.type !== 'dbTable') return n;
        const shouldSelect = n.id === selectedTable || n.id === inspectTableId;
        const data = n.data as TableNodeData;
        if (data.isSelected === shouldSelect) return n;
        changed = true;
        return { ...n, data: { ...data, isSelected: shouldSelect } };
      });
      return changed ? next : prev;
    });
  }, [selectedTable, inspectTableId, setNodes]);

  useEffect(() => {
    if (useCanvasEdges) return;
    setEdges((prev) =>
      applyEdgeHighlightState(prev, {
        hoveredId: hoveredNodeId,
        hoveredEdgeId,
        inspectEdgeMeta,
        expandedTables: view.expandedTables,
        tableById,
        showColumnLabels: view.showColumnLabels,
      })
    );
  }, [
    useCanvasEdges,
    hoveredNodeId,
    hoveredEdgeId,
    inspectEdgeMeta,
    view.expandedTables,
    tableById,
    view.showColumnLabels,
    setEdges,
  ]);

  return { nodes, edges, onNodesChange, onEdgesChange, groupKeys, groupBoundsRef };
}
