import { Badge, Box, Group, Stack, Text, useComputedColorScheme } from '@mantine/core';
import { notifications } from '@mantine/notifications';
import {
  Background,
  type Connection,
  ConnectionMode,
  Controls,
  type Edge,
  MiniMap,
  type Node,
  type NodeTypes,
  ReactFlow,
  ReactFlowProvider,
  useEdgesState,
  useNodesState,
  useReactFlow,
} from '@xyflow/react';
import '@xyflow/react/dist/style.css';
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { api } from '../api';
import { useAuthz } from '../auth/AuthzContext';
import {
  formatTableId,
  type ProjectConfig,
  type ProjectScopeFilter,
  resolveProjectScope,
  type SchemaResponse,
  type TableDef,
} from '../types';
import type { BusinessRuleSectionId } from './BusinessRulesPanel';
import {
  ErLinkMappingModal,
  ErRelationshipInspectorDrawer,
  ErTableInspectorDrawer,
  type LinkDraft,
} from './diagram/ErInspectorDrawer';
import { ErTableNode } from './diagram/ErTableNode';
import { ErToolbar } from './diagram/ErToolbar';
import {
  applyEdgeHighlightState,
  applyNodeHighlightState,
  collectRuleChips,
  computeHierarchicalLayout,
  computeTableGraphMaps,
  downloadErDiagramSvg,
  type EdgeMeta,
  type LayoutDirection,
  parseColFromHandle,
  resolveTableConfig,
  type TableNodeData,
} from './diagram/erLayoutAndExport';

interface ErDiagramProps {
  workspace: string;
  schema: SchemaResponse;
  config: ProjectConfig;
  selectedTable: string | null;
  canEdit?: boolean;
  onSelectTable: (tableKey: string, focusSection?: BusinessRuleSectionId, focusColumn?: string) => void;
  onMappingCreated: () => Promise<void>;
  onOpenScopeModal?: () => void;
}

const NODE_TYPES: NodeTypes = {
  dbTable: ErTableNode,
};

function ErDiagramCanvas({
  workspace,
  schema,
  config,
  selectedTable,
  canEdit = true,
  onSelectTable,
  onMappingCreated,
  onOpenScopeModal,
}: ErDiagramProps) {
  const { fitView, setCenter, getNode, getNodes } = useReactFlow();
  const { can } = useAuthz();
  const canEditSchema = can('SCHEMA_EDIT');
  const colorScheme = useComputedColorScheme('light');
  const isDark = colorScheme === 'dark';

  const projectScope = useMemo(
    () => resolveProjectScope(schema.tables, config.projectTables),
    [schema.tables, config.projectTables]
  );

  const hasAnyBusinessRules = useMemo(
    () => schema.tables.some((t) => collectRuleChips(resolveTableConfig(t, config)).length > 0),
    [schema.tables, config]
  );

  const [direction, setDirection] = useState<LayoutDirection>('LR');
  const [scopeFilter, setScopeFilter] = useState<ProjectScopeFilter>(() =>
    (config.projectTables?.length ?? 0) > 0 ? 'with_fk' : 'all'
  );
  const [showRulesOverlay, setShowRulesOverlay] = useState<boolean>(true);
  const [showColumnLabels, setShowColumnLabels] = useState<boolean>(false);
  const [hoveredId, setHoveredId] = useState<string | null>(null);
  const [hoveredEdgeId, setHoveredEdgeId] = useState<string | null>(null);
  const [hoveredEdgeMeta, setHoveredEdgeMeta] = useState<EdgeMeta | null>(null);
  const [inspectTableId, setInspectTableId] = useState<string | null>(null);
  const [inspectEdgeMeta, setInspectEdgeMeta] = useState<EdgeMeta | null>(null);
  const [expandedTables, setExpandedTables] = useState<Set<string>>(() => new Set());

  const prevWorkspaceRef = useRef(workspace);
  useEffect(() => {
    prevWorkspaceRef.current = workspace;
    setScopeFilter(projectScope.hasScope ? 'with_fk' : 'all');
  }, [workspace, projectScope.hasScope]);

  const visibleTableIdSet = useMemo(() => {
    if (!projectScope.hasScope || scopeFilter === 'all') {
      return new Set(schema.tables.map((t) => formatTableId(t.id)));
    }
    return scopeFilter === 'project' ? projectScope.coreIds : projectScope.corePlusFkIds;
  }, [schema.tables, projectScope, scopeFilter]);

  const toggleExpandTable = useCallback((nodeId: string) => {
    setExpandedTables((prev) => {
      const next = new Set(prev);
      if (next.has(nodeId)) next.delete(nodeId);
      else next.add(nodeId);
      return next;
    });
  }, []);

  const handleColumnClick = useCallback(
    (nodeId: string, colName: string) => {
      onSelectTable(nodeId, undefined, colName);
    },
    [onSelectTable]
  );

  // Drag-to-Link Mapping Modal
  const [linkDraft, setLinkDraft] = useState<LinkDraft | null>(null);
  const [linkName, setLinkName] = useState('');
  const [linkParentCols, setLinkParentCols] = useState<string[]>([]);
  const [linkChildCols, setLinkChildCols] = useState<string[]>([]);
  const [linkSaving, setLinkSaving] = useState(false);

  const dataSources = useMemo(() => schema.dataSources ?? [], [schema.dataSources]);
  const isMultiDs = dataSources.length > 1;

  const dsIndexMap = useMemo(() => {
    const m = new Map<string, number>();
    dataSources.forEach((ds, i) => {
      m.set(ds.id, i);
    });
    return m;
  }, [dataSources]);

  const tableById = useMemo(() => {
    const m = new Map<string, TableDef>();
    schema.tables.forEach((t) => {
      m.set(formatTableId(t.id), t);
    });
    return m;
  }, [schema.tables]);

  const { neighborsByTable, connectedColsByTable } = useMemo(
    () => computeTableGraphMaps(schema.tables),
    [schema.tables]
  );

  const buildLayout = useCallback(
    (dir: LayoutDirection, expandedSet: Set<string>) =>
      computeHierarchicalLayout({
        schema,
        config,
        direction: dir,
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
        onToggleExpand: toggleExpandTable,
        onColumnClick: handleColumnClick,
      }),
    [
      schema,
      config,
      selectedTable,
      inspectTableId,
      isMultiDs,
      dsIndexMap,
      isDark,
      connectedColsByTable,
      tableById,
      toggleExpandTable,
      handleColumnClick,
      visibleTableIdSet,
      showRulesOverlay,
      showColumnLabels,
      canEdit,
    ]
  );

  const [nodes, setNodes, onNodesChange] = useNodesState<Node<TableNodeData>>([]);
  const [edges, setEdges, onEdgesChange] = useEdgesState<Edge<EdgeMeta>>([]);

  const schemaSignature = useMemo(
    () =>
      `${schema.workspace}|${direction}|${scopeFilter}|${Array.from(visibleTableIdSet).join(',')}|${schema.tables
        .map((t) => `${formatTableId(t.id)}:${t.foreignKeys.length}`)
        .join(',')}|${isDark}`,
    [schema, direction, scopeFilter, visibleTableIdSet, isDark]
  );

  const buildLayoutRef = useRef(buildLayout);
  buildLayoutRef.current = buildLayout;
  const expandedTablesRef = useRef(expandedTables);
  expandedTablesRef.current = expandedTables;
  const fitViewRef = useRef(fitView);
  fitViewRef.current = fitView;
  const lastLayoutSigRef = useRef('');

  useEffect(() => {
    lastLayoutSigRef.current = schemaSignature;
    const { builtNodes, builtEdges } = buildLayoutRef.current(direction, expandedTablesRef.current);
    setNodes(builtNodes);
    setEdges(builtEdges);
    const timer = window.setTimeout(() => fitViewRef.current({ padding: 0.08, maxZoom: 1.25, duration: 220 }), 70);
    return () => window.clearTimeout(timer);
  }, [schemaSignature, direction, setNodes, setEdges]);

  // Apply lineage highlight, exact edge column highlighting, rule overlay, & label toggle without resetting positions
  useEffect(() => {
    setNodes((prev) =>
      applyNodeHighlightState(prev, {
        hoveredId,
        hoveredEdgeMeta,
        inspectEdgeMeta,
        selectedTable,
        inspectTableId,
        neighborsByTable,
        expandedTables,
        showRulesOverlay,
      })
    );

    setEdges((prev) =>
      applyEdgeHighlightState(prev, {
        hoveredId,
        hoveredEdgeId,
        inspectEdgeMeta,
        expandedTables,
        tableById,
        showColumnLabels,
      })
    );
  }, [
    hoveredId,
    hoveredEdgeId,
    hoveredEdgeMeta,
    inspectEdgeMeta,
    selectedTable,
    inspectTableId,
    neighborsByTable,
    expandedTables,
    tableById,
    showRulesOverlay,
    showColumnLabels,
    setNodes,
    setEdges,
  ]);

  const handleResetLayout = () => {
    const { builtNodes, builtEdges } = buildLayout(direction, expandedTables);
    setNodes(builtNodes.map((n) => ({ ...n, position: { ...n.position } })));
    setEdges(builtEdges);
    window.setTimeout(() => fitView({ padding: 0.08, maxZoom: 1.25, duration: 250 }), 70);
  };

  const handleFocusTable = (fq: string | null) => {
    if (!fq) return;
    const node = getNode(fq);
    if (node) {
      setCenter(node.position.x + 144, node.position.y + 110, { zoom: 1.05, duration: 350 });
      setInspectEdgeMeta(null);
      setInspectTableId(fq);
    }
  };

  const handleConnect = useCallback(
    (conn: Connection) => {
      if (!conn.source || !conn.target || conn.source === conn.target) return;
      const srcDef = tableById.get(conn.source);
      const tgtDef = tableById.get(conn.target);
      if (!srcDef || !tgtDef) return;

      const srcCol = parseColFromHandle(conn.sourceHandle);
      const tgtCol = parseColFromHandle(conn.targetHandle);

      const isSrcPk = srcCol != null && srcDef.primaryKeyColumns.some((p) => p.toUpperCase() === srcCol.toUpperCase());
      const isTgtPk = tgtCol != null && tgtDef.primaryKeyColumns.some((p) => p.toUpperCase() === tgtCol.toUpperCase());
      const flipToTargetAsParent = isTgtPk && !isSrcPk;

      const parentId = flipToTargetAsParent ? conn.target : conn.source;
      const childId = flipToTargetAsParent ? conn.source : conn.target;
      const parentDef = flipToTargetAsParent ? tgtDef : srcDef;
      const childDef = flipToTargetAsParent ? srcDef : tgtDef;
      let parentCol = flipToTargetAsParent ? tgtCol : srcCol;
      let childCol = flipToTargetAsParent ? srcCol : tgtCol;

      if (!parentCol && !childCol) {
        const shared = childDef.columns.find((cc) =>
          parentDef.columns.some((pc) => pc.name.toLowerCase() === cc.name.toLowerCase())
        );
        if (shared) {
          childCol = shared.name;
          parentCol =
            parentDef.columns.find((pc) => pc.name.toLowerCase() === shared.name.toLowerCase())?.name ?? shared.name;
        }
      }

      setLinkDraft({ parentId, childId });
      setLinkName(`MAP_${childDef.id.name.toUpperCase()}_TO_${parentDef.id.name.toUpperCase()}`);
      setLinkParentCols(parentCol ? [parentCol] : []);
      setLinkChildCols(childCol ? [childCol] : []);
    },
    [tableById]
  );

  function handleSwapLinkDirection() {
    if (!linkDraft) return;
    const newParentId = linkDraft.childId;
    const newChildId = linkDraft.parentId;
    const newParentDef = tableById.get(newParentId);
    const newChildDef = tableById.get(newChildId);
    setLinkDraft({ parentId: newParentId, childId: newChildId });
    setLinkParentCols(linkChildCols);
    setLinkChildCols(linkParentCols);
    if (newParentDef && newChildDef) {
      setLinkName(`MAP_${newChildDef.id.name.toUpperCase()}_TO_${newParentDef.id.name.toUpperCase()}`);
    }
  }

  async function handleSaveDraggedLink() {
    if (!linkDraft || linkChildCols.length === 0 || linkChildCols.length !== linkParentCols.length) return;
    setLinkSaving(true);
    try {
      await api.addMapping(workspace, {
        name: linkName.trim() || `MAP_${Date.now()}`,
        sourceTable: linkDraft.childId,
        sourceColumns: linkChildCols,
        targetTable: linkDraft.parentId,
        targetColumns: linkParentCols,
      });
      setLinkDraft(null);
      notifications.show({
        title: 'Relationship linked',
        message: 'Added mapping to schema dependency graph.',
        color: 'teal',
      });
      await onMappingCreated();
    } catch (e) {
      notifications.show({ title: 'Could not link tables', message: String(e), color: 'red' });
    } finally {
      setLinkSaving(false);
    }
  }

  function handleExportSvg() {
    downloadErDiagramSvg(workspace, getNodes(), edges, direction);
  }

  const inspectTable = inspectTableId ? (tableById.get(inspectTableId) ?? null) : null;
  const inspectIncoming = useMemo(() => {
    if (!inspectTableId) return [];
    return schema.tables.flatMap((t) =>
      t.foreignKeys
        .filter((fk) => formatTableId(fk.targetTable) === inspectTableId)
        .map((fk) => ({ child: formatTableId(t.id), fk }))
    );
  }, [schema.tables, inspectTableId]);

  return (
    <Stack gap="xs">
      <ErToolbar
        isMultiDs={isMultiDs}
        dataSources={dataSources}
        projectScope={projectScope}
        scopeFilter={scopeFilter}
        onScopeFilterChange={setScopeFilter}
        onOpenScopeModal={onOpenScopeModal}
        hasAnyBusinessRules={hasAnyBusinessRules}
        showRulesOverlay={showRulesOverlay}
        onToggleRulesOverlay={() => setShowRulesOverlay((v) => !v)}
        showColumnLabels={showColumnLabels}
        onToggleColumnLabels={() => setShowColumnLabels((v) => !v)}
        tables={schema.tables}
        visibleTableIdSet={visibleTableIdSet}
        onFocusTable={handleFocusTable}
        direction={direction}
        onDirectionChange={setDirection}
        onExportSvg={handleExportSvg}
        onResetLayout={handleResetLayout}
      />

      <Box
        pos="relative"
        h="calc(100vh - 140px)"
        mih={600}
        style={{
          border: '1px solid var(--sdg-border)',
          borderRadius: 12,
          background: 'var(--sdg-surface-bg)',
          overflow: 'hidden',
          boxShadow: 'var(--sdg-shadow-sm)',
        }}
      >
        <ReactFlow
          nodes={nodes}
          edges={edges}
          nodeTypes={NODE_TYPES}
          connectionMode={ConnectionMode.Loose}
          onNodesChange={onNodesChange}
          onEdgesChange={onEdgesChange}
          onConnect={canEditSchema ? handleConnect : undefined}
          elevateEdgesOnSelect
          minZoom={0.35}
          maxZoom={1.75}
          fitView
          fitViewOptions={{ padding: 0.08, maxZoom: 1.25 }}
          onNodeMouseEnter={(_, node) => setHoveredId(node.id)}
          onNodeMouseLeave={() => setHoveredId(null)}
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
            if (edge.data) setInspectEdgeMeta(edge.data);
          }}
          onNodeClick={(_, node) => {
            setInspectEdgeMeta(null);
            setInspectTableId(node.id);
          }}
        >
          <Background gap={18} size={1} />
          <Controls />
          <MiniMap
            zoomable
            pannable
            maskColor={colorScheme === 'dark' ? 'rgba(14, 17, 23, 0.65)' : 'rgba(241, 245, 249, 0.7)'}
            style={{ width: 150, height: 100 }}
          />
        </ReactFlow>

        {/* Live hovered-edge relationship HUD */}
        {hoveredEdgeMeta && (
          <Box
            pos="absolute"
            bottom={14}
            left={56}
            px="sm"
            py={6}
            style={{
              pointerEvents: 'none',
              background: 'var(--sdg-surface-bg)',
              border: '1px solid var(--sdg-border-strong)',
              borderRadius: 8,
              boxShadow: 'var(--sdg-shadow-md)',
              zIndex: 30,
            }}
          >
            <Group gap="xs" wrap="nowrap">
              <Badge size="xs" variant="light" color={hoveredEdgeMeta.crossSource ? 'teal' : 'indigo'}>
                {hoveredEdgeMeta.crossSource ? 'Cross-DB / Mapped' : hoveredEdgeMeta.isSelf ? 'Self-Ref' : 'SQL FK'}
              </Badge>
              <Text size="xs" ff="monospace" fw={600}>
                {hoveredEdgeMeta.parentTable} ({hoveredEdgeMeta.parentCols.join(', ')}) → {hoveredEdgeMeta.childTable} (
                {hoveredEdgeMeta.childCols.join(', ')})
              </Text>
              <Badge size="xs" variant="default" color="gray">
                {hoveredEdgeMeta.cardinalityLabel}
              </Badge>
            </Group>
          </Box>
        )}
      </Box>

      <ErTableInspectorDrawer
        inspectTable={inspectTable}
        inspectTableId={inspectTableId}
        inspectIncoming={inspectIncoming}
        dsIndexMap={dsIndexMap}
        canEdit={canEdit}
        onClose={() => setInspectTableId(null)}
        onSelectTable={onSelectTable}
      />

      <ErRelationshipInspectorDrawer
        inspectEdgeMeta={inspectEdgeMeta}
        onClose={() => setInspectEdgeMeta(null)}
        onSelectTable={onSelectTable}
      />

      <ErLinkMappingModal
        linkDraft={linkDraft}
        linkName={linkName}
        linkParentCols={linkParentCols}
        linkChildCols={linkChildCols}
        linkSaving={linkSaving}
        tableById={tableById}
        onClose={() => setLinkDraft(null)}
        onSwapDirection={handleSwapLinkDirection}
        onLinkNameChange={setLinkName}
        onLinkParentColsChange={setLinkParentCols}
        onLinkChildColsChange={setLinkChildCols}
        onSave={handleSaveDraggedLink}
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
