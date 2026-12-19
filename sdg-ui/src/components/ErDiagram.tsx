import { memo, useCallback, useEffect, useMemo, useState } from 'react';
import {
  Background,
  ConnectionMode,
  Controls,
  Handle,
  MarkerType,
  MiniMap,
  Position,
  ReactFlow,
  ReactFlowProvider,
  useEdgesState,
  useNodesState,
  useReactFlow,
  useUpdateNodeInternals,
  type Connection,
  type Edge,
  type Node,
  type NodeProps,
  type NodeTypes,
} from '@xyflow/react';
import '@xyflow/react/dist/style.css';
import {
  Badge,
  Box,
  Button,
  Divider,
  Drawer,
  Group,
  Modal,
  MultiSelect,
  ScrollArea,
  SegmentedControl,
  Select,
  Stack,
  Table,
  Text,
  TextInput,
  Tooltip,
  useComputedColorScheme,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import {
  ArrowLeftRight,
  ArrowRight,
  ChevronDown,
  ChevronUp,
  Download,
  GitBranch,
  KeyRound,
  Link2,
  RotateCcw,
  Search,
  ShieldCheck,
  SlidersHorizontal,
  Tag,
} from 'lucide-react';
import { api } from '../api';
import { useAuthz } from '../auth/AuthzContext';
import {
  formatDialectLabel,
  formatSqlTableName,
  formatTableId,
  resolveProjectScope,
  type ForeignKeyDef,
  type ProjectConfig,
  type ProjectScopeFilter,
  type SchemaResponse,
  type TableConfig,
  type TableDef,
} from '../types';
import { formatSqlType } from '../utils/sqlTypeFormat';
import type { BusinessRuleSectionId } from './BusinessRulesPanel';
import { dataSourceColor } from './DataSourcesView';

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

type LayoutDirection = 'LR' | 'TD';

interface EdgeMeta extends Record<string, unknown> {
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

interface DbTableNodeData extends Record<string, unknown> {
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

const DEFAULT_VISIBLE_COLS = 10;

function parseColFromHandle(handleId?: string | null): string | null {
  if (!handleId || !handleId.startsWith('col:')) return null;
  const lastColon = handleId.lastIndexOf(':');
  if (lastColon <= 4) return null;
  return handleId.slice(4, lastColon);
}

function resolveColumnHandle(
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

function resolveTableConfig(table: TableDef, config: ProjectConfig): TableConfig | undefined {
  const fq = formatTableId(table.id);
  return config.tables?.[fq] ?? config.tables?.[formatSqlTableName(table.id)] ?? config.tables?.[table.id.name];
}

function collectRuleChips(tc: TableConfig | undefined): string[] {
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

function summarizeEdgeCardinality(childTable: TableDef, tc: TableConfig | undefined, fk: ForeignKeyDef, isSelf: boolean): string {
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

function estimateCardHeight(table: TableDef, expanded: boolean, hasRuleStrip: boolean): number {
  const visible = expanded ? table.columns.length : Math.min(table.columns.length, DEFAULT_VISIBLE_COLS);
  const hasFooter = table.columns.length > DEFAULT_VISIBLE_COLS;
  return 58 + (hasRuleStrip ? 30 : 0) + visible * 27 + (hasFooter ? 28 : 0);
}

const DbTableNode = memo(function DbTableNode({ id, data }: NodeProps<Node<DbTableNodeData>>) {
  const {
    table,
    dsColor,
    isMultiDs,
    rowsLabel,
    mode,
    isSelected,
    dimmed,
    direction,
    pkSet,
    fkSet,
    connectedColSet,
    highlightedColSet,
    ruleChips,
    showRulesOverlay,
    expanded,
    canEdit,
    onToggleExpand,
    onColumnClick,
  } = data;

  const updateNodeInternals = useUpdateNodeInternals();
  useEffect(() => {
    updateNodeInternals(id);
  }, [id, expanded, direction, showRulesOverlay, table.columns.length, updateNodeInternals]);

  const visibleCols = expanded ? table.columns : table.columns.slice(0, DEFAULT_VISIBLE_COLS);
  const hiddenCount = Math.max(0, table.columns.length - DEFAULT_VISIBLE_COLS);
  const canToggle = table.columns.length > DEFAULT_VISIBLE_COLS;

  return (
    <div
      className={`sdg-er-node${dimmed ? ' sdg-er-node--dimmed' : ''}`}
      style={{
        borderColor: isSelected ? `var(--mantine-color-${dsColor}-6)` : undefined,
        boxShadow: isSelected ? `0 0 0 2px var(--mantine-color-${dsColor}-2), var(--sdg-shadow-md)` : undefined,
      }}
    >
      {direction === 'TD' && (
        <Handle
          id="tbl:T"
          type="source"
          position={Position.Top}
          className="sdg-col-handle sdg-col-handle--active"
          title={`Drag to link ${table.id.name}`}
        />
      )}

      {/* Clean table header with subtle datasource indicator */}
      <div
        className="sdg-er-node-header"
        style={{
          padding: '8px 12px',
          background: `var(--mantine-color-${dsColor}-light)`,
          borderBottom: `1px solid var(--mantine-color-${dsColor}-light-hover)`,
        }}
      >
        <Handle
          id="tbl:L"
          type="source"
          position={Position.Left}
          className="sdg-col-handle sdg-col-handle--active"
          title={`Drag to link ${table.id.name}`}
        />
        <Group justify="space-between" wrap="nowrap" gap={6} mb={2}>
          <Group gap={5} wrap="nowrap" style={{ minWidth: 0 }}>
            {isMultiDs && table.id.dataSource && (
              <Badge size="xs" color={dsColor} variant="filled" style={{ flexShrink: 0 }}>
                {table.id.dataSource}
              </Badge>
            )}
            {table.id.schema && (
              <Text size="xs" c="dimmed" truncate>
                {table.id.schema}
              </Text>
            )}
          </Group>
          <Badge size="xs" color={mode === 'SKIP' ? 'gray' : dsColor} variant="white" style={{ flexShrink: 0 }}>
            {rowsLabel}
          </Badge>
        </Group>
        <Text fw={700} size="sm" truncate title={formatSqlTableName(table.id)}>
          {table.id.name}
        </Text>
        <Handle
          id="tbl:R"
          type="source"
          position={Position.Right}
          className="sdg-col-handle sdg-col-handle--active"
          title={`Drag to link ${table.id.name}`}
        />
      </div>

      {/* Optional Business Rules Overlay strip */}
      {showRulesOverlay && ruleChips.length > 0 && (
        <div className="sdg-er-rules-strip">
          {ruleChips.slice(0, 3).map((chip) => (
            <Badge key={chip} size="xs" variant="default" color="gray" fz="10px" px={5}>
              {chip}
            </Badge>
          ))}
          {ruleChips.length > 3 && (
            <Badge size="xs" variant="light" color="indigo" fz="10px" px={5}>
              +{ruleChips.length - 3}
            </Badge>
          )}
        </div>
      )}

      {/* Column list with per-column left & right handles + direct click-to-edit */}
      <div>
        {visibleCols.map((col) => {
          const upper = col.name.toUpperCase();
          const isPk = pkSet.has(upper);
          const isFk = fkSet.has(upper);
          const isConnected = connectedColSet.has(upper);
          const isHighlighted = highlightedColSet.has(upper);
          const editableCol = canEdit && !col.systemManaged && !isFk;
          const handleCls = `sdg-col-handle${isHighlighted || isConnected || isPk || isFk ? ' sdg-col-handle--active' : ''}`;
          const rowCls = `sdg-er-node-row sdg-er-node-row--col${isHighlighted ? ' sdg-er-node-row--highlighted' : ''}${editableCol ? ' sdg-er-node-row--clickable nodrag' : ''}`;
          return (
            <div
              key={col.name}
              className={rowCls}
              title={
                editableCol
                  ? `Click to edit rule for ${table.id.name}.${col.name}`
                  : `${table.id.name}.${col.name} (${formatSqlType(col, { lowercase: true })})`
              }
              onClick={
                editableCol
                  ? (e) => {
                      e.stopPropagation();
                      onColumnClick(id, col.name);
                    }
                  : undefined
              }
            >
              <Handle
                id={`col:${col.name}:L`}
                type="source"
                position={Position.Left}
                className={handleCls}
                title={`Drag from ${table.id.name}.${col.name} to link`}
              />
              <Group gap={5} wrap="nowrap" style={{ minWidth: 0 }}>
                {isPk ? (
                  <KeyRound size={11} color="var(--mantine-color-orange-6)" style={{ flexShrink: 0 }} />
                ) : isFk ? (
                  <Link2 size={11} color="var(--mantine-color-indigo-5)" style={{ flexShrink: 0 }} />
                ) : (
                  <span style={{ width: 11, flexShrink: 0 }} />
                )}
                <Text size="xs" fw={isHighlighted || isPk || isFk ? 600 : 400} truncate>
                  {col.name}
                </Text>
              </Group>
              <Text size="xs" c="dimmed" ff="monospace" style={{ flexShrink: 0, fontSize: 10.5 }}>
                {formatSqlType(col, { lowercase: true })}
              </Text>
              <Handle
                id={`col:${col.name}:R`}
                type="source"
                position={Position.Right}
                className={handleCls}
                title={`Drag from ${table.id.name}.${col.name} to link`}
              />
            </div>
          );
        })}
        {canToggle && (
          <div
            className="sdg-er-node-row sdg-er-node-row--expand nodrag nopan"
            onClick={(e) => {
              e.stopPropagation();
              onToggleExpand(id);
            }}
            title={expanded ? 'Collapse extra columns' : 'Expand all columns to inspect or link directly'}
          >
            <Group gap={4} wrap="nowrap">
              {expanded ? <ChevronUp size={12} /> : <ChevronDown size={12} />}
              <Text size="xs" c="dimmed" fw={500}>
                {expanded
                  ? 'Show fewer columns'
                  : `+${hiddenCount} more column${hiddenCount === 1 ? '' : 's'} · expand`}
              </Text>
            </Group>
          </div>
        )}
      </div>

      {direction === 'TD' && (
        <Handle
          id="tbl:B"
          type="source"
          position={Position.Bottom}
          className="sdg-col-handle sdg-col-handle--active"
          title={`Drag to link ${table.id.name}`}
        />
      )}
    </div>
  );
});

const NODE_TYPES: NodeTypes = {
  dbTable: DbTableNode,
};

function computeHierarchyLevels(tables: TableDef[]): Map<string, number> {
  const tableSet = new Set(tables.map((t) => formatTableId(t.id)));
  const parentsMap = new Map<string, string[]>();

  for (const t of tables) {
    const id = formatTableId(t.id);
    const parents = t.foreignKeys
      .map((fk) => formatTableId(fk.targetTable))
      .filter((p) => p !== id && tableSet.has(p));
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

function formatDataSourceBadge(name: string, dialectLabel: string): string {
  return name.toLowerCase().includes(dialectLabel.toLowerCase()) ? name : `${name} (${dialectLabel})`;
}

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

  useEffect(() => {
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
  const [linkDraft, setLinkDraft] = useState<{ parentId: string; childId: string } | null>(null);
  const [linkName, setLinkName] = useState('');
  const [linkParentCols, setLinkParentCols] = useState<string[]>([]);
  const [linkChildCols, setLinkChildCols] = useState<string[]>([]);
  const [linkSaving, setLinkSaving] = useState(false);

  const dataSources = schema.dataSources ?? [];
  const isMultiDs = dataSources.length > 1;

  const dsIndexMap = useMemo(() => {
    const m = new Map<string, number>();
    dataSources.forEach((ds, i) => m.set(ds.id, i));
    return m;
  }, [dataSources]);

  const tableById = useMemo(() => {
    const m = new Map<string, TableDef>();
    schema.tables.forEach((t) => m.set(formatTableId(t.id), t));
    return m;
  }, [schema.tables]);

  const { neighborsByTable, connectedColsByTable } = useMemo(() => {
    const neighbors = new Map<string, Set<string>>();
    const cols = new Map<string, Set<string>>();
    const addCol = (tbl: string, colName: string) => {
      if (!cols.has(tbl)) cols.set(tbl, new Set());
      cols.get(tbl)!.add(colName.toUpperCase());
    };
    for (const t of schema.tables) {
      const child = formatTableId(t.id);
      if (!neighbors.has(child)) neighbors.set(child, new Set([child]));
      for (const fk of t.foreignKeys) {
        const parent = formatTableId(fk.targetTable);
        neighbors.get(child)!.add(parent);
        if (!neighbors.has(parent)) neighbors.set(parent, new Set([parent]));
        neighbors.get(parent)!.add(child);
        fk.sourceColumns.forEach((c) => addCol(child, c));
        fk.targetColumns.forEach((c) => addCol(parent, c));
      }
    }
    return { neighborsByTable: neighbors, connectedColsByTable: cols };
  }, [schema.tables]);

  const buildLayout = useCallback(
    (dir: LayoutDirection, expandedSet: Set<string>) => {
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

      const builtNodes: Node<DbTableNodeData>[] = [];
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
            dir === 'LR'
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
              direction: dir,
              pkSet,
              fkSet,
              connectedColSet,
              highlightedColSet: new Set<string>(),
              ruleChips,
              showRulesOverlay,
              expanded: expandedSet.has(fq),
              canEdit,
              onToggleExpand: toggleExpandTable,
              onColumnClick: handleColumnClick,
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
    },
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

  const [nodes, setNodes, onNodesChange] = useNodesState<Node<DbTableNodeData>>([]);
  const [edges, setEdges, onEdgesChange] = useEdgesState<Edge<EdgeMeta>>([]);

  const schemaSignature = useMemo(
    () =>
      `${schema.workspace}|${direction}|${scopeFilter}|${Array.from(visibleTableIdSet).join(',')}|${schema.tables
        .map((t) => `${formatTableId(t.id)}:${t.foreignKeys.length}`)
        .join(',')}|${isDark}`,
    [schema, direction, scopeFilter, visibleTableIdSet, isDark]
  );

  useEffect(() => {
    const { builtNodes, builtEdges } = buildLayout(direction, expandedTables);
    setNodes(builtNodes);
    setEdges(builtEdges);
    const timer = window.setTimeout(() => fitView({ padding: 0.08, maxZoom: 1.25, duration: 220 }), 70);
    return () => window.clearTimeout(timer);
  }, [schemaSignature]);

  // Apply lineage highlight, exact edge column highlighting, rule overlay, & label toggle without resetting positions
  useEffect(() => {
    const edgeFocus = hoveredEdgeMeta ?? inspectEdgeMeta;
    const activeNeighbors = edgeFocus
      ? new Set([edgeFocus.parentTable, edgeFocus.childTable])
      : hoveredId
        ? neighborsByTable.get(hoveredId) ?? new Set([hoveredId])
        : null;

    setNodes((prev) =>
      prev.map((n) => {
        const hl = new Set<string>();
        if (edgeFocus) {
          if (n.id === edgeFocus.parentTable) {
            edgeFocus.parentCols.forEach((c) => hl.add(c.toUpperCase()));
          }
          if (n.id === edgeFocus.childTable) {
            edgeFocus.childCols.forEach((c) => hl.add(c.toUpperCase()));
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
      })
    );

    setEdges((prev) =>
      prev.map((e) => {
        const meta = e.data;
        const isEdgeActive =
          (hoveredEdgeId != null && e.id === hoveredEdgeId) ||
          (inspectEdgeMeta != null && meta?.fkName === inspectEdgeMeta.fkName && meta?.childTable === inspectEdgeMeta.childTable);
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
          label: isEdgeActive || showColumnLabels ? meta?.columnPairLabel ?? e.label : meta?.cardinalityLabel ?? e.label,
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
          parentCol = parentDef.columns.find((pc) => pc.name.toLowerCase() === shared.name.toLowerCase())?.name ?? shared.name;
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
      notifications.show({ title: 'Relationship linked', message: 'Added mapping to schema dependency graph.', color: 'teal' });
      await onMappingCreated();
    } catch (e) {
      notifications.show({ title: 'Could not link tables', message: String(e), color: 'red' });
    } finally {
      setLinkSaving(false);
    }
  }

  function handleExportSvg() {
    const liveNodes = getNodes();
    if (liveNodes.length === 0) return;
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
        const color = (e.style?.stroke as string) || '#6366f1';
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
        const d = n.data as DbTableNodeData;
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

    const svg = `<svg xmlns="http://www.w3.org/2000/svg" viewBox="${minX - pad} ${minY - pad} ${vbW} ${vbH}" width="${vbW}" height="${vbH}" style="background:#fafafa"><defs><marker id="arrow" viewBox="0 0 10 10" refX="8" refY="5" markerWidth="6" markerHeight="6" orient="auto-start-reverse"><path d="M 0 0 L 10 5 L 0 10 z" fill="#6366f1"/></marker></defs>${svgEdges}${svgNodes}</svg>`;
    const blob = new Blob([svg], { type: 'image/svg+xml;charset=utf-8' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = `${workspace}-er-diagram.svg`;
    a.click();
    URL.revokeObjectURL(url);
  }

  const inspectTable = inspectTableId ? tableById.get(inspectTableId) ?? null : null;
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
      <Group justify="space-between" align="center" wrap="wrap" gap="xs">
        <Group gap={6} wrap="wrap" style={{ flex: '1 1 220px', minWidth: 0 }}>
          {isMultiDs &&
            dataSources.map((ds, i) => (
              <Tooltip key={ds.id} label={formatDataSourceBadge(ds.name, formatDialectLabel(ds.dialect))}>
                <Badge size="sm" color={dataSourceColor(i)} variant="light" style={{ flexShrink: 0, cursor: 'default' }}>
                  {ds.id}
                </Badge>
              </Tooltip>
            ))}
          <Text size="xs" c="dimmed">
            Click column to edit rule · Click edge to inspect · Drag dots to link
          </Text>
        </Group>

        <Group gap={6} wrap="wrap" style={{ flexShrink: 0 }}>
          {projectScope.hasScope && (
            <SegmentedControl
              size="xs"
              color="indigo"
              value={scopeFilter}
              onChange={(v) => setScopeFilter(v as ProjectScopeFilter)}
              data={[
                { label: `Project (${projectScope.coreIds.size})`, value: 'project' },
                { label: `+ FK (${projectScope.corePlusFkIds.size})`, value: 'with_fk' },
                { label: `All (${schema.tables.length})`, value: 'all' },
              ]}
            />
          )}
          {projectScope.hasScope && onOpenScopeModal && (
            <Button
              size="compact-xs"
              variant="light"
              color="indigo"
              leftSection={<SlidersHorizontal size={12} />}
              onClick={onOpenScopeModal}
            >
              Edit Scope
            </Button>
          )}
          {hasAnyBusinessRules && (
            <Tooltip label="Show active business rule chips directly on table cards">
              <Button
                size="compact-xs"
                variant={showRulesOverlay ? 'light' : 'default'}
                color={showRulesOverlay ? 'indigo' : 'gray'}
                leftSection={<ShieldCheck size={12} />}
                onClick={() => setShowRulesOverlay((v) => !v)}
              >
                Rules
              </Button>
            </Tooltip>
          )}
          <Tooltip label={showColumnLabels ? 'Showing column names on all edges (click for compact cardinality)' : 'Show FK column names on all edges'}>
            <Button
              size="compact-xs"
              variant={showColumnLabels ? 'light' : 'default'}
              color={showColumnLabels ? 'indigo' : 'gray'}
              leftSection={<Tag size={12} />}
              onClick={() => setShowColumnLabels((v) => !v)}
            >
              FK Labels
            </Button>
          </Tooltip>
          <Select
            size="xs"
            w={165}
            searchable
            clearable
            placeholder="Focus table..."
            leftSection={<Search size={12} />}
            data={schema.tables
              .filter((t) => visibleTableIdSet.has(formatTableId(t.id)))
              .map((t) => ({
                value: formatTableId(t.id),
                label: isMultiDs ? `${t.id.name} (${t.id.dataSource})` : formatSqlTableName(t.id),
              }))}
            onChange={handleFocusTable}
          />
          <SegmentedControl
            size="xs"
            value={direction}
            onChange={(v) => setDirection(v as LayoutDirection)}
            data={[
              { label: 'Horizontal', value: 'LR' },
              { label: 'Vertical', value: 'TD' },
            ]}
          />
          <Button size="compact-xs" variant="default" leftSection={<Download size={12} />} onClick={handleExportSvg}>
            SVG
          </Button>
          <Button size="compact-xs" variant="default" leftSection={<RotateCcw size={12} />} onClick={handleResetLayout}>
            Reset
          </Button>
        </Group>
      </Group>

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

      {/* Quick Table Inspector Drawer */}
      <Drawer
        opened={inspectTable != null}
        onClose={() => setInspectTableId(null)}
        position="right"
        size="md"
        title={
          inspectTable ? (
            <Group gap="xs">
              {inspectTable.id.dataSource && (
                <Badge size="sm" color={dataSourceColor(dsIndexMap.get(inspectTable.id.dataSource) ?? 0)}>
                  {inspectTable.id.dataSource}
                </Badge>
              )}
              <Text fw={700} size="md">
                {formatSqlTableName(inspectTable.id)}
              </Text>
            </Group>
          ) : null
        }
      >
        {inspectTable && inspectTableId && (
          <Stack gap="md">
            <Button
              fullWidth
              leftSection={<SlidersHorizontal size={15} />}
              rightSection={<ArrowRight size={15} />}
              onClick={() => {
                const target = inspectTableId;
                setInspectTableId(null);
                onSelectTable(target);
              }}
            >
              Edit Table &amp; Column Rules
            </Button>

            <Divider label={`Columns (${inspectTable.columns.length})`} labelPosition="left" />
            <ScrollArea.Autosize mah={360}>
              <Table fz="xs" striped withTableBorder highlightOnHover>
                <Table.Thead>
                  <Table.Tr>
                    <Table.Th>Column</Table.Th>
                    <Table.Th>Type</Table.Th>
                    <Table.Th>Flags</Table.Th>
                  </Table.Tr>
                </Table.Thead>
                <Table.Tbody>
                  {inspectTable.columns.map((c) => {
                    const isPk = inspectTable.primaryKeyColumns.some((p) => p.toUpperCase() === c.name.toUpperCase());
                    const isFk = inspectTable.foreignKeys.some((fk) =>
                      fk.sourceColumns.some((sc) => sc.toUpperCase() === c.name.toUpperCase())
                    );
                    const clickable = canEdit && !c.systemManaged && !isFk;
                    return (
                      <Table.Tr
                        key={c.name}
                        style={{ cursor: clickable ? 'pointer' : 'default' }}
                        onClick={
                          clickable
                            ? () => {
                                const target = inspectTableId;
                                setInspectTableId(null);
                                onSelectTable(target, undefined, c.name);
                              }
                            : undefined
                        }
                      >
                        <Table.Td fw={600}>{c.name}</Table.Td>
                        <Table.Td ff="monospace">{formatSqlType(c)}</Table.Td>
                        <Table.Td>
                          <Group gap={4}>
                            {isPk && (
                              <Badge size="xs" color="orange" variant="light">
                                PK
                              </Badge>
                            )}
                            {isFk && (
                              <Badge size="xs" color="indigo" variant="light">
                                FK
                              </Badge>
                            )}
                            {!c.nullable && (
                              <Badge size="xs" color="gray" variant="outline">
                                NOT NULL
                              </Badge>
                            )}
                          </Group>
                        </Table.Td>
                      </Table.Tr>
                    );
                  })}
                </Table.Tbody>
              </Table>
            </ScrollArea.Autosize>

            {(inspectTable.foreignKeys.length > 0 || inspectIncoming.length > 0) && (
              <>
                <Divider label="Relationships" labelPosition="left" />
                <Stack gap={6}>
                  {inspectTable.foreignKeys.map((fk) => (
                    <Group key={fk.name} gap="xs" wrap="nowrap">
                      <Badge size="xs" color={fk.logical ? 'teal' : 'indigo'} variant="light">
                        {fk.logical ? 'Mapped Parent' : 'Parent FK'}
                      </Badge>
                      <Text size="xs" ff="monospace" truncate>
                        {fk.sourceColumns.join(', ')} → {formatTableId(fk.targetTable)} ({fk.targetColumns.join(', ')})
                      </Text>
                    </Group>
                  ))}
                  {inspectIncoming.map(({ child, fk }) => (
                    <Group key={`${child}:${fk.name}`} gap="xs" wrap="nowrap">
                      <Badge size="xs" color="gray" variant="light">
                        Child
                      </Badge>
                      <Text size="xs" ff="monospace" truncate>
                        {child} ({fk.sourceColumns.join(', ')})
                      </Text>
                    </Group>
                  ))}
                </Stack>
              </>
            )}
          </Stack>
        )}
      </Drawer>

      {/* Relationship / Edge Inspector Drawer */}
      <Drawer
        opened={inspectEdgeMeta != null}
        onClose={() => setInspectEdgeMeta(null)}
        position="right"
        size="sm"
        title={
          inspectEdgeMeta ? (
            <Group gap="xs">
              <GitBranch size={15} color="var(--mantine-color-indigo-6)" />
              <Text fw={700} size="sm">
                Relationship Inspector
              </Text>
            </Group>
          ) : null
        }
      >
        {inspectEdgeMeta && (
          <Stack gap="md">
            <Group gap="xs">
              <Badge size="sm" variant="light" color={inspectEdgeMeta.crossSource ? 'teal' : 'indigo'}>
                {inspectEdgeMeta.crossSource ? 'Logical / Cross-DB Mapping' : inspectEdgeMeta.isSelf ? 'Self-Referencing Tree' : 'Physical SQL Foreign Key'}
              </Badge>
              <Badge size="sm" variant="default" color="gray" ff="monospace">
                {inspectEdgeMeta.cardinalityLabel}
              </Badge>
            </Group>

            <Stack gap={6} p="sm" style={{ border: '1px solid var(--sdg-border)', borderRadius: 8 }}>
              <Text size="11px" fw={600} c="dimmed" tt="uppercase">
                Parent (Source of Truth)
              </Text>
              <Text size="xs" ff="monospace" fw={600}>
                {inspectEdgeMeta.parentTable} ({inspectEdgeMeta.parentCols.join(', ')})
              </Text>
              <Divider my={4} />
              <Text size="11px" fw={600} c="dimmed" tt="uppercase">
                Child (Receives Matching Keys)
              </Text>
              <Text size="xs" ff="monospace" fw={600}>
                {inspectEdgeMeta.childTable} ({inspectEdgeMeta.childCols.join(', ')})
              </Text>
              <Divider my={4} />
              <Group justify="space-between">
                <Text size="xs" c="dimmed">
                  Parent sampling skew
                </Text>
                <Badge size="xs" variant="light" color="gray">
                  {inspectEdgeMeta.skewLabel}
                </Badge>
              </Group>
              <Group justify="space-between">
                <Text size="xs" c="dimmed">
                  Constraint name
                </Text>
                <Text size="11px" ff="monospace" c="dimmed">
                  {inspectEdgeMeta.fkName}
                </Text>
              </Group>
            </Stack>

            <Stack gap="xs">
              <Button
                fullWidth
                leftSection={<SlidersHorizontal size={14} />}
                rightSection={<ArrowRight size={14} />}
                onClick={() => {
                  const target = inspectEdgeMeta.childTable;
                  const section: BusinessRuleSectionId = inspectEdgeMeta.isSelf ? 'hierarchy' : 'cardinality';
                  setInspectEdgeMeta(null);
                  onSelectTable(target, section);
                }}
              >
                {inspectEdgeMeta.isSelf ? 'Configure Tree Depth Limit' : 'Tune Child Row Count & Skew'}
              </Button>
              {!inspectEdgeMeta.isSelf && (
                <Button
                  fullWidth
                  variant="default"
                  leftSection={<ShieldCheck size={14} />}
                  onClick={() => {
                    const target = inspectEdgeMeta.childTable;
                    setInspectEdgeMeta(null);
                    onSelectTable(target, 'scoped-fk');
                  }}
                >
                  Configure Same-Owner Tenant Scope
                </Button>
              )}
            </Stack>
          </Stack>
        )}
      </Drawer>

      {/* Drag-to-Link Relationship Modal */}
      <Modal
        opened={linkDraft != null}
        onClose={() => setLinkDraft(null)}
        title="Link Tables (Cross-DB / Logical Foreign Key)"
        size="md"
      >
        {linkDraft && (
          <Stack gap="sm">
            <Group justify="space-between" align="center" wrap="nowrap" gap="xs">
              <Text size="xs" c="dimmed" style={{ minWidth: 0 }}>
                <b>Parent (source of truth):</b> <code>{linkDraft.parentId}</code>
                <br />
                <b>Child (receives matching values):</b> <code>{linkDraft.childId}</code>
              </Text>
              <Button
                size="compact-xs"
                variant="light"
                color="indigo"
                leftSection={<ArrowLeftRight size={13} />}
                onClick={handleSwapLinkDirection}
                style={{ flexShrink: 0 }}
              >
                Swap Parent ↔ Child
              </Button>
            </Group>
            <TextInput label="Mapping Name" value={linkName} onChange={(e) => setLinkName(e.currentTarget.value)} />
            <MultiSelect
              label={`Parent Column(s) — ${linkDraft.parentId}`}
              placeholder="Pick parent column(s)"
              searchable
              data={(tableById.get(linkDraft.parentId)?.columns ?? []).map((c) => ({
                value: c.name,
                label: `${c.name} (${formatSqlType(c, { lowercase: true })})`,
              }))}
              value={linkParentCols}
              onChange={setLinkParentCols}
            />
            <MultiSelect
              label={`Child Column(s) — ${linkDraft.childId}`}
              placeholder="Pick child column(s)"
              searchable
              data={(tableById.get(linkDraft.childId)?.columns ?? []).map((c) => ({
                value: c.name,
                label: `${c.name} (${formatSqlType(c, { lowercase: true })})`,
              }))}
              value={linkChildCols}
              onChange={setLinkChildCols}
            />
            {linkChildCols.length > 0 && linkParentCols.length > 0 && linkChildCols.length !== linkParentCols.length && (
              <Text size="xs" c="red">
                Select the same number of Parent and Child columns ({linkParentCols.length} vs {linkChildCols.length}).
              </Text>
            )}
            <Group justify="flex-end" mt="xs">
              <Button variant="default" onClick={() => setLinkDraft(null)}>
                Cancel
              </Button>
              <Button
                color="indigo"
                loading={linkSaving}
                disabled={linkChildCols.length === 0 || linkChildCols.length !== linkParentCols.length}
                onClick={handleSaveDraggedLink}
              >
                Save Relationship
              </Button>
            </Group>
          </Stack>
        )}
      </Modal>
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
