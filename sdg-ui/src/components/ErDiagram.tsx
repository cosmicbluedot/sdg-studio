import { Box, Stack, useComputedColorScheme } from '@mantine/core';
import { useReducedMotion } from '@mantine/hooks';
import {
  Background,
  ConnectionMode,
  Controls,
  type Edge,
  MiniMap,
  type NodeTypes,
  ReactFlow,
  ReactFlowProvider,
  useReactFlow,
} from '@xyflow/react';
import '@xyflow/react/dist/style.css';
import { GitBranch } from 'lucide-react';
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useAuthz } from '../auth/AuthzContext';
import {
  formatTableId,
  type ProjectConfig,
  type ProjectScopeFilter,
  resolveProjectScope,
  type SchemaResponse,
} from '../types';
import type { BusinessRuleSectionId } from './BusinessRulesPanel';
import { type ErCanvasEdgesHandle, ErCanvasEdgesLayer, type ErViewport } from './diagram/ErCanvasEdgesLayer';
import { ErCanvasMinimap, type ErCanvasMinimapHandle } from './diagram/ErCanvasMinimap';
import { ErEmptyState, ErHoveredEdgeHud } from './diagram/ErEmptyState';
import { ErDiagramOverlays } from './diagram/ErInspectorDrawer';
import { ErRelationshipsTable } from './diagram/ErRelationshipsTable';
import { ErSchemaGroupNode } from './diagram/ErSchemaGroupNode';
import { ErSpatialHudBar } from './diagram/ErSpatialHudBar';
import { ErTableNode, type ErZoomTier, ErZoomTierContext } from './diagram/ErTableNode';
import { ErToolbar } from './diagram/ErToolbar';
import { buildErGraphIndex, computeLineageCone } from './diagram/erGraphIndex';
import {
  collectRuleChips,
  downloadErDiagramSvg,
  type EdgeMeta,
  ER_CARD_WIDTH,
  resolveTableConfig,
} from './diagram/erLayoutAndExport';
import {
  applyErCanvasHover,
  computeIncomingRelationships,
  computeUnionBounds,
  createErCanvasEdgePointerHandlers,
  nextErZoomTier,
  useErAutoCollapseLargeSchema,
  useErCanvasInteractions,
  useErCanvasKeyboardNav,
  useErSpotlightShortcut,
} from './diagram/useErCanvasState';
import { useErDiagramLayout } from './diagram/useErDiagramLayout';
import { useErLinkMapping } from './diagram/useErLinkMapping';
import { StudioPageHeader } from './ui';

interface ErDiagramProps {
  workspace: string;
  schema: SchemaResponse;
  config: ProjectConfig;
  selectedTable: string | null;
  isDirty?: boolean;
  canEdit?: boolean;
  onSelectTable: (tableKey: string, focusSection?: BusinessRuleSectionId, focusColumn?: string) => void;
  onConfigChange?: (updated: ProjectConfig) => void;
  onSaveConfig?: (updated: ProjectConfig) => Promise<void>;
  onUpdateProjectScope?: (nextProjectTables: string[]) => Promise<void> | void;
  onMappingCreated: () => Promise<void>;
  onOpenScopeModal?: () => void;
  onOpenUploadDdl?: () => void;
  onOpenLiveDb?: () => void;
}

const NODE_TYPES: NodeTypes = { dbTable: ErTableNode, erSchemaGroup: ErSchemaGroupNode };
const EMPTY_EDGES: Edge<EdgeMeta>[] = [];

function ErDiagramCanvas({
  workspace,
  schema,
  config,
  selectedTable,
  isDirty = false,
  canEdit = true,
  onSelectTable,
  onConfigChange,
  onSaveConfig,
  onUpdateProjectScope,
  onMappingCreated,
  onOpenScopeModal,
  onOpenUploadDdl,
  onOpenLiveDb,
}: ErDiagramProps) {
  const { fitView, fitBounds, setCenter, getNode, getNodes, screenToFlowPosition } = useReactFlow();
  const { can } = useAuthz();
  const canEditSchema = can('SCHEMA_EDIT');
  const isDark = useComputedColorScheme('light') === 'dark';
  const reduceMotion = useReducedMotion();
  const animMs = useCallback((ms: number) => (reduceMotion ? 0 : ms), [reduceMotion]);

  const canvasWrapRef = useRef<HTMLDivElement | null>(null);
  const edgesCanvasRef = useRef<ErCanvasEdgesHandle | null>(null);
  const minimapRef = useRef<ErCanvasMinimapHandle | null>(null);
  const focusInputRef = useRef<HTMLInputElement | null>(null);
  const viewportRef = useRef<ErViewport>({ x: 0, y: 0, zoom: 1 });
  const activeHoverRef = useRef<string | null>(null);

  const projectScope = useMemo(
    () => resolveProjectScope(schema.tables, config.projectTables),
    [schema.tables, config.projectTables]
  );
  const hasAnyBusinessRules = useMemo(
    () => schema.tables.some((t) => collectRuleChips(resolveTableConfig(t, config)).length > 0),
    [schema.tables, config]
  );

  const view = useErCanvasInteractions();
  const [scopeFilter, setScopeFilter] = useState<ProjectScopeFilter>(() =>
    (config.projectTables?.length ?? 0) > 0 ? 'with_fk' : 'all'
  );
  const [hoveredEdgeId, setHoveredEdgeId] = useState<string | null>(null);
  const [hoveredEdgeMeta, setHoveredEdgeMeta] = useState<EdgeMeta | null>(null);
  const [hoveredNodeId, setHoveredNodeId] = useState<string | null>(null);
  const [inspectTableId, setInspectTableId] = useState<string | null>(null);
  const [rulesDrawerTableKey, setRulesDrawerTableKey] = useState<string | null>(null);
  const [focusTableValue, setFocusTableValue] = useState<string | null>(null);
  const [inspectEdgeMeta, setInspectEdgeMeta] = useState<EdgeMeta | null>(null);
  const [zoomTier, setZoomTier] = useState<ErZoomTier>('full');

  const groupBoundsRef = useRef(new Map<string, { x: number; y: number; width: number; height: number }>());
  const handleFitAllBounds = useCallback(() => {
    const union = computeUnionBounds(groupBoundsRef.current);
    if (union) fitBounds(union, { padding: 0.06, duration: animMs(240) });
    else fitView({ padding: 0.08, maxZoom: 1.25, duration: animMs(220) });
  }, [fitBounds, fitView, animMs]);

  const coneAnchorCandidate = inspectTableId ?? focusTableValue ?? selectedTable;
  const handleToggleConeShortcut = useCallback(() => {
    if (view.lineageCone) view.setLineageCone(null);
    else if (coneAnchorCandidate) view.setLineageCone({ anchorId: coneAnchorCandidate, hops: 1 });
  }, [view.lineageCone, view.setLineageCone, coneAnchorCandidate]);

  useErSpotlightShortcut(focusInputRef, { onFitAll: handleFitAllBounds, onToggleCone: handleToggleConeShortcut });

  const resetViewState = view.resetViewState;
  const setBackTrailId = view.setBackTrailId;

  useEffect(() => {
    void workspace;
    setScopeFilter(projectScope.hasScope ? 'with_fk' : 'all');
    resetViewState();
    setRulesDrawerTableKey(null);
  }, [workspace, projectScope.hasScope, resetViewState]);

  const dataSources = useMemo(() => schema.dataSources ?? [], [schema.dataSources]);
  const isMultiDs = dataSources.length > 1;
  const dsIndexMap = useMemo(() => new Map(dataSources.map((ds, i) => [ds.id, i])), [dataSources]);
  const graphIndex = useMemo(() => buildErGraphIndex(schema.tables), [schema.tables]);
  const { tableById, neighborsByTable, connectedColsByTable } = graphIndex;

  const baseVisibleSet = useMemo(() => {
    if (!projectScope.hasScope || scopeFilter === 'all') {
      return new Set(schema.tables.map((t) => formatTableId(t.id)));
    }
    return scopeFilter === 'project' ? projectScope.coreIds : projectScope.corePlusFkIds;
  }, [schema.tables, projectScope, scopeFilter]);

  const coneIds = useMemo(
    () => (view.lineageCone ? computeLineageCone(graphIndex, view.lineageCone.anchorId, view.lineageCone.hops) : null),
    [graphIndex, view.lineageCone]
  );
  const visibleTableIdSet = coneIds ?? baseVisibleSet;
  const visibleTableCount = visibleTableIdSet.size;
  const useCanvasEdges = visibleTableCount > 24;
  const effectiveZoomTier: ErZoomTier = useCanvasEdges ? zoomTier : 'full';

  const linkMapping = useErLinkMapping({ workspace, tableById, onMappingCreated });
  const kbNav = useErCanvasKeyboardNav({
    tables: schema.tables,
    config,
    visibleTableIdSet,
    neighborsByTable,
    tableById,
    onInspectTable: (id) => {
      setInspectEdgeMeta(null);
      setInspectTableId(id);
    },
    onInspectEdge: (meta) => {
      setInspectTableId(null);
      setInspectEdgeMeta(meta);
    },
  });

  const handleColumnClick = useCallback(
    (nodeId: string, colName: string) => onSelectTable(nodeId, undefined, colName),
    [onSelectTable]
  );

  const handlePortalJump = useCallback(
    (fromId: string, targetHubId: string) => {
      const node = getNode(targetHubId);
      if (!node) return;
      setBackTrailId(fromId);
      setCenter(node.position.x + ER_CARD_WIDTH / 2, node.position.y + 90, { zoom: 0.95, duration: animMs(300) });
      setInspectEdgeMeta(null);
      setInspectTableId(targetHubId);
    },
    [getNode, setCenter, animMs, setBackTrailId]
  );

  const handleFitGroup = useCallback(
    (groupKey: string) => {
      const b = groupBoundsRef.current.get(groupKey);
      if (b) fitBounds(b, { padding: 0.08, duration: animMs(280) });
    },
    [fitBounds, animMs]
  );

  const activeInspectEdge = inspectEdgeMeta ?? kbNav.activeCycleEdge;
  const effectiveSelectedNodeId = inspectTableId ?? kbNav.focusedNodeId;

  const {
    nodes,
    edges,
    onNodesChange,
    onEdgesChange,
    groupKeys,
    groupBoundsRef: layoutBoundsRef,
  } = useErDiagramLayout({
    schema,
    config,
    view,
    scopeFilter,
    visibleTableIdSet,
    visibleTableCount,
    selectedTable,
    inspectTableId: effectiveSelectedNodeId,
    isMultiDs,
    dsIndexMap,
    isDark,
    connectedColsByTable,
    tableById,
    canEdit,
    useCanvasEdges,
    hoveredNodeId,
    hoveredEdgeId,
    inspectEdgeMeta: activeInspectEdge,
    handleFitGroup,
    handlePortalJump,
    handleColumnClick,
    fitView,
    animMs,
  });
  groupBoundsRef.current = layoutBoundsRef.current;

  const resetAutoCollapse = useErAutoCollapseLargeSchema({
    workspace,
    scopeFilter,
    visibleTableCount,
    groupKeys,
    setCollapsedGroups: view.setCollapsedGroups,
  });

  const handleViewportMove = useCallback(
    (_: unknown, vp: ErViewport) => {
      viewportRef.current = vp;
      edgesCanvasRef.current?.redraw(vp);
      const wrap = canvasWrapRef.current;
      minimapRef.current?.redraw(vp, wrap?.clientWidth ?? 1200, wrap?.clientHeight ?? 700);
      if (useCanvasEdges) setZoomTier((cur) => nextErZoomTier(cur, vp.zoom));
    },
    [useCanvasEdges]
  );

  const handleFocusTable = (fq: string | null) => {
    setFocusTableValue(fq);
    if (!fq) return;
    kbNav.setFocusedNodeId(fq);
    const node = getNode(fq);
    if (node) {
      if (inspectTableId && inspectTableId !== fq) view.setBackTrailId(inspectTableId);
      setCenter(node.position.x + ER_CARD_WIDTH / 2, node.position.y + 110, { zoom: 1.0, duration: animMs(320) });
      setInspectEdgeMeta(null);
      setInspectTableId(fq);
    }
  };

  const handleResetLayout = () => {
    resetAutoCollapse();
    view.resetViewState();
    window.setTimeout(handleFitAllBounds, 70);
  };

  const allGroupsCollapsed = groupKeys.length > 0 && groupKeys.every((k) => view.collapsedGroups.has(k));
  const toggleAllGroups = () => view.setCollapsedGroups(allGroupsCollapsed ? new Set() : new Set(groupKeys));
  const inspectTable = inspectTableId ? (tableById.get(inspectTableId) ?? null) : null;
  const inspectIncoming = useMemo(
    () => computeIncomingRelationships(schema.tables, inspectTableId),
    [schema.tables, inspectTableId]
  );

  const canvasEdgeHandlers = createErCanvasEdgePointerHandlers({
    useCanvasEdges,
    screenToFlowPosition,
    edgesCanvasRef,
    viewportRef,
    setHoveredEdgeId,
    setHoveredEdgeMeta,
    setInspectTableId,
    setInspectEdgeMeta,
  });

  if (schema.tables.length === 0) {
    return (
      <Stack gap="sm">
        <StudioPageHeader
          title="Entity-Relationship Graph"
          workspace={workspace}
          icon={<GitBranch size={16} aria-hidden="true" />}
          order={5}
        />
        <ErEmptyState canEdit={canEdit} onOpenUploadDdl={onOpenUploadDdl} onOpenLiveDb={onOpenLiveDb} />
      </Stack>
    );
  }

  return (
    <Stack gap="xs">
      <StudioPageHeader
        title="Entity-Relationship Graph"
        workspace={workspace}
        icon={<GitBranch size={16} aria-hidden="true" />}
        order={5}
      />
      <ErToolbar
        isMultiDs={isMultiDs}
        dataSources={dataSources}
        projectScope={projectScope}
        scopeFilter={scopeFilter}
        onScopeFilterChange={(next) => {
          view.setLineageCone(null);
          setScopeFilter(next);
        }}
        onOpenScopeModal={onOpenScopeModal}
        hasAnyBusinessRules={hasAnyBusinessRules}
        showRulesOverlay={view.showRulesOverlay}
        onToggleRulesOverlay={() => view.setShowRulesOverlay((v) => !v)}
        showColumnLabels={view.showColumnLabels}
        onToggleColumnLabels={() => view.setShowColumnLabels((v) => !v)}
        tables={schema.tables}
        visibleTableIdSet={visibleTableIdSet}
        focusTableValue={focusTableValue}
        onFocusTable={handleFocusTable}
        focusInputRef={focusInputRef}
        groupCount={groupKeys.length}
        allGroupsCollapsed={allGroupsCollapsed}
        onToggleAllGroups={toggleAllGroups}
        direction={view.direction}
        onDirectionChange={view.setDirection}
        viewMode={view.viewMode}
        onViewModeChange={view.setViewMode}
        onExportSvg={() => downloadErDiagramSvg(workspace, getNodes(), edges, view.direction)}
        onResetLayout={handleResetLayout}
      />

      {view.viewMode === 'table' ? (
        <ErRelationshipsTable
          tables={schema.tables}
          config={config}
          visibleTableIdSet={visibleTableIdSet}
          onInspectEdge={(meta) => {
            setInspectTableId(null);
            setInspectEdgeMeta(meta);
          }}
          onSelectTable={onSelectTable}
        />
      ) : (
        <Box
          ref={canvasWrapRef}
          component="section"
          tabIndex={0}
          aria-label="Entity-Relationship diagram canvas. Use arrow keys to step tables, E to cycle relationships, Enter to inspect."
          onKeyDown={kbNav.handleCanvasKeyDown}
          className="sdg-er-canvas-wrap"
          pos="relative"
          h="calc(100vh - 180px)"
          mih={560}
          {...canvasEdgeHandlers}
          style={{
            border: '1px solid var(--sdg-border)',
            borderRadius: 12,
            background: 'var(--sdg-surface-bg)',
            overflow: 'hidden',
            boxShadow: 'var(--sdg-shadow-sm)',
          }}
        >
          <div
            aria-live="polite"
            aria-atomic="true"
            style={{
              position: 'absolute',
              width: 1,
              height: 1,
              overflow: 'hidden',
              clip: 'rect(0 0 0 0)',
              whiteSpace: 'nowrap',
            }}
          >
            {kbNav.liveAnnouncement}
          </div>
          <ErZoomTierContext.Provider value={effectiveZoomTier}>
            {useCanvasEdges && (
              <ErCanvasEdgesLayer
                ref={edgesCanvasRef}
                edges={edges}
                isDark={isDark}
                activeNodeId={hoveredNodeId ?? effectiveSelectedNodeId}
                activeEdgeId={hoveredEdgeId}
                showColumnLabels={view.showColumnLabels}
                initialViewport={viewportRef.current}
              />
            )}
            <ReactFlow
              nodes={nodes}
              edges={useCanvasEdges ? EMPTY_EDGES : edges}
              nodeTypes={NODE_TYPES}
              connectionMode={ConnectionMode.Loose}
              onNodesChange={onNodesChange}
              onEdgesChange={onEdgesChange}
              onConnect={canEditSchema ? linkMapping.handleConnect : undefined}
              onlyRenderVisibleElements={nodes.length > 40}
              panOnScroll
              panOnScrollSpeed={1.15}
              zoomOnPinch
              elevateEdgesOnSelect
              minZoom={0.08}
              maxZoom={1.75}
              fitView
              fitViewOptions={{ padding: 0.08, maxZoom: 1.25 }}
              onMoveStart={() => canvasWrapRef.current?.setAttribute('data-panning', 'true')}
              onMove={handleViewportMove}
              onMoveEnd={() => canvasWrapRef.current?.removeAttribute('data-panning')}
              onNodeMouseEnter={(_, node) => {
                if (node.type === 'erSchemaGroup') return;
                setHoveredNodeId(node.id);
                if (useCanvasEdges)
                  applyErCanvasHover(canvasWrapRef.current, activeHoverRef, neighborsByTable, node.id);
              }}
              onNodeMouseLeave={() => {
                setHoveredNodeId(null);
                if (useCanvasEdges) applyErCanvasHover(canvasWrapRef.current, activeHoverRef, neighborsByTable, null);
              }}
              onEdgeMouseEnter={(_, edge) => {
                setHoveredEdgeId(edge.id);
                setHoveredEdgeMeta(edge.data ?? null);
              }}
              onEdgeMouseLeave={() => {
                setHoveredEdgeId(null);
                setHoveredEdgeMeta(null);
              }}
              onEdgeClick={(_, edge) => {
                setInspectTableId(null);
                if (edge.data && !edge.data.isMetaEdge) setInspectEdgeMeta(edge.data);
              }}
              onNodeClick={(_, node) => {
                if (node.type === 'erSchemaGroup') return;
                kbNav.setFocusedNodeId(node.id);
                setInspectEdgeMeta(null);
                setInspectTableId(node.id);
              }}
            >
              <Background gap={18} size={1} />
              <Controls onFitView={handleFitAllBounds} />
              {nodes.length <= 48 && (
                <MiniMap
                  zoomable
                  pannable
                  maskColor={isDark ? 'rgba(14, 17, 23, 0.65)' : 'rgba(241, 245, 249, 0.7)'}
                  style={{ width: 150, height: 100 }}
                />
              )}
            </ReactFlow>
          </ErZoomTierContext.Provider>
          {nodes.length > 48 && (
            <ErCanvasMinimap
              ref={minimapRef}
              nodes={nodes}
              isDark={isDark}
              onJumpToWorld={(wx, wy) =>
                setCenter(wx, wy, { zoom: Math.max(0.45, viewportRef.current.zoom), duration: animMs(220) })
              }
            />
          )}
          <ErSpatialHudBar
            backTrailId={view.backTrailId}
            lineageCone={view.lineageCone}
            visibleTableIds={visibleTableIdSet}
            tableById={tableById}
            canEdit={canEdit}
            onUpdateProjectScope={onUpdateProjectScope}
            onJumpBack={(prev) => {
              view.setBackTrailId(null);
              handleFocusTable(prev);
            }}
            onSetConeHops={(hops) => view.lineageCone && view.setLineageCone({ ...view.lineageCone, hops })}
            onClearCone={() => view.setLineageCone(null)}
          />
          {hoveredEdgeMeta && <ErHoveredEdgeHud meta={hoveredEdgeMeta} />}
        </Box>
      )}

      <ErDiagramOverlays
        workspace={workspace}
        schema={schema}
        config={config}
        isDirty={isDirty}
        canEdit={canEdit}
        visibleTableIdSet={visibleTableIdSet}
        inspectTable={inspectTable}
        inspectTableId={inspectTableId}
        inspectIncoming={inspectIncoming}
        inspectEdgeMeta={inspectEdgeMeta}
        rulesDrawerTableKey={rulesDrawerTableKey}
        dsIndexMap={dsIndexMap}
        tableById={tableById}
        linkMapping={linkMapping}
        onCloseInspectTable={() => setInspectTableId(null)}
        onCloseInspectEdge={() => setInspectEdgeMeta(null)}
        onOpenRulesDrawer={setRulesDrawerTableKey}
        onCloseRulesDrawer={() => setRulesDrawerTableKey(null)}
        onSelectRulesDrawerTable={setRulesDrawerTableKey}
        onIsolateCone={(fq, hops) => view.setLineageCone({ anchorId: fq, hops })}
        onSelectTable={onSelectTable}
        onConfigChange={onConfigChange}
        onSaveConfig={onSaveConfig}
      />
    </Stack>
  );
}

export function ErDiagram(props: ErDiagramProps) {
  return (
    <ReactFlowProvider>
      <ErDiagramCanvas {...props} />
    </ReactFlowProvider>
  );
}
