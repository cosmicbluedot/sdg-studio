import { type Edge, type Node, type NodeHandle, Position } from '@xyflow/react';
import { formatTableId, type ProjectConfig, type SchemaResponse, type TableConfig, type TableDef } from '../../types';
import { dataSourceColor } from '../sources/sourceHelpers';
import {
  assignRanksWithSinkPull,
  buildDagEdges,
  buildPrecomputedNodeHandles,
  layoutGroupInternals,
  layoutStandaloneTray,
  orderRanksByMedian,
  packGroupsSkyline,
} from './erDagHelpers';
import { computeWeakComponents, STAR_HUB_MIN_IN_DEGREE } from './erGraphIndex';
import {
  collectRuleChips,
  DEFAULT_VISIBLE_COLS,
  type EdgeMeta,
  ER_CARD_WIDTH,
  ER_GROUP_HEADER_HEIGHT,
  ER_GROUP_PAD_X,
  ER_GROUP_PAD_Y,
  ER_SUPER_NODE_HEIGHT,
  ER_SUPER_NODE_WIDTH,
  estimateCardHeight,
  type LayoutDirection,
  type PortalStubInfo,
  resolveTableConfig,
  type SchemaGroupNodeData,
  type TableNodeData,
} from './erGraphMetrics';

export { buildPrecomputedNodeHandles } from './erDagHelpers';

export type ErAnyNodeData = TableNodeData | SchemaGroupNodeData;

export interface CompoundErDagLayoutParams {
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
  enableCompoundFrames?: boolean;
  collapsedGroups?: Set<string>;
  expandedHubWires?: Set<string>;
  onToggleGroup?: (groupKey: string) => void;
  onFitGroup?: (groupKey: string) => void;
  onToggleHubWires?: (hubId: string) => void;
  onPortalJump?: (fromTableId: string, targetHubId: string) => void;
  onToggleExpand: (nodeId: string) => void;
  onColumnClick: (nodeId: string, colName: string) => void;
}

export interface CompoundErDagLayoutResult {
  builtNodes: Node<ErAnyNodeData>[];
  builtEdges: Edge<EdgeMeta>[];
  groupKeys: string[];
  starHubIds: Set<string>;
  groupBoundsByKey: Map<string, { x: number; y: number; width: number; height: number }>;
}

function buildRowsLabel(tc: TableConfig | undefined, config: ProjectConfig): { mode: string; rowsLabel: string } {
  const mode = tc?.mode ?? 'GENERATE';
  if (mode === 'SKIP') return { mode, rowsLabel: 'Skipped' };
  if (mode === 'SEED_FILE') return { mode, rowsLabel: 'CSV Seed' };
  if (mode === 'EXISTING_DB') return { mode, rowsLabel: 'Live DB' };
  if (tc?.lifecycleChain?.steps?.length) return { mode, rowsLabel: 'Lifecycle' };
  if (tc?.stateMachine?.states?.length) return { mode, rowsLabel: 'Workflow' };
  if ((tc?.parentCardinalityRules?.length ?? 0) > 0) return { mode, rowsLabel: 'Conditional' };
  if (tc?.minPerParent != null && tc?.maxPerParent != null) {
    return { mode, rowsLabel: `${tc.minPerParent}–${tc.maxPerParent}×` };
  }
  return { mode, rowsLabel: `${tc?.rows ?? config.defaultRows} rows` };
}

interface PlacedGroup {
  key: string;
  label: string;
  subtitle?: string;
  accentColor: string;
  tableCount: number;
  externalFkCount: number;
  isStandaloneTray?: boolean;
  isHubLane?: boolean;
  collapsed: boolean;
  width: number;
  height: number;
  localPos: Map<string, { x: number; y: number }>;
  memberIds: string[];
}

export function computeCompoundErDagLayout(params: CompoundErDagLayoutParams): CompoundErDagLayoutResult {
  const {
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
    enableCompoundFrames = true,
    collapsedGroups = new Set<string>(),
    expandedHubWires = new Set<string>(),
    onToggleGroup = () => {},
    onFitGroup = () => {},
    onToggleHubWires,
    onPortalJump,
    onToggleExpand,
    onColumnClick,
  } = params;

  const order = schema.plan?.insertOrder ?? [];
  const tables = (order.length > 0 ? order.map((tp) => tp.table) : schema.tables).filter((t) =>
    visibleTableIdSet.has(formatTableId(t.id))
  );
  const useCompound = enableCompoundFrames && tables.length > 16;

  const visibleParents = new Map<string, string[]>();
  const visibleChildren = new Map<string, string[]>();
  const deferredEdges = new Set<string>();
  for (const d of schema.plan?.deferredCycleUpdates ?? []) {
    if (d.sourceTable && d.targetTable) {
      deferredEdges.add(`${formatTableId(d.sourceTable)}->${formatTableId(d.targetTable)}`);
    }
  }
  for (const t of tables) {
    const id = formatTableId(t.id);
    visibleParents.set(id, []);
    visibleChildren.set(id, []);
  }
  for (const t of tables) {
    const cid = formatTableId(t.id);
    const seen = new Set<string>();
    for (const fk of t.foreignKeys) {
      const pid = formatTableId(fk.targetTable);
      if (pid === cid || !visibleTableIdSet.has(pid) || seen.has(pid)) continue;
      seen.add(pid);
      visibleParents.get(cid)!.push(pid);
      visibleChildren.get(pid)!.push(cid);
    }
  }

  const starHubIds = new Set<string>();
  if (useCompound && tables.length > 40) {
    for (const [id, kids] of visibleChildren.entries()) {
      if (kids.length >= STAR_HUB_MIN_IN_DEGREE) starHubIds.add(id);
    }
  }

  const nonHubParents = new Map<string, string[]>();
  const nonHubChildren = new Map<string, string[]>();
  for (const t of tables) {
    const id = formatTableId(t.id);
    nonHubParents.set(
      id,
      (visibleParents.get(id) ?? []).filter((p) => !starHubIds.has(p))
    );
    nonHubChildren.set(
      id,
      (visibleChildren.get(id) ?? []).filter((c) => !starHubIds.has(c))
    );
  }

  const cardHeights = new Map<string, number>();
  const ruleChipsById = new Map<string, string[]>();
  const tableConfigById = new Map<string, TableConfig | undefined>();
  for (const t of tables) {
    const fq = formatTableId(t.id);
    const tc = resolveTableConfig(t, config);
    const chips = collectRuleChips(tc);
    tableConfigById.set(fq, tc);
    ruleChipsById.set(fq, chips);
    cardHeights.set(fq, estimateCardHeight(t, expandedSet.has(fq), showRulesOverlay && chips.length > 0));
  }

  const portalStubsByTable = new Map<string, Map<string, PortalStubInfo[]>>();
  const hiddenStubCountByTable = new Map<string, number>();
  if (starHubIds.size > 0) {
    for (const t of tables) {
      const cid = formatTableId(t.id);
      if (starHubIds.has(cid)) continue;
      for (const fk of t.foreignKeys) {
        const pid = formatTableId(fk.targetTable);
        if (!starHubIds.has(pid) || expandedHubWires.has(pid)) continue;
        const pDef = tableById.get(pid);
        const colName = fk.sourceColumns[0];
        if (!colName) continue;
        const upper = colName.toUpperCase();
        const colIdx = t.columns.findIndex((c) => c.name.toUpperCase() === upper);
        const isVisible = expandedSet.has(cid) || (colIdx >= 0 && colIdx < DEFAULT_VISIBLE_COLS);
        const dsColor = pDef?.id.dataSource ? dataSourceColor(dsIndexMap.get(pDef.id.dataSource) ?? 0) : 'indigo';
        const stub: PortalStubInfo = {
          fkName: fk.name,
          hubTableId: pid,
          hubShortLabel: `${pDef?.id.name ?? pid}.${fk.targetColumns[0] ?? 'id'}`,
          dsColor,
        };
        if (isVisible) {
          let map = portalStubsByTable.get(cid);
          if (!map) {
            map = new Map();
            portalStubsByTable.set(cid, map);
          }
          const arr = map.get(upper) ?? [];
          arr.push(stub);
          map.set(upper, arr);
        } else {
          hiddenStubCountByTable.set(cid, (hiddenStubCountByTable.get(cid) ?? 0) + 1);
        }
      }
    }
  }

  const builtNodes: Node<ErAnyNodeData>[] = [];
  const nodeById = new Map<string, Node>();
  const groupKeyByTable = new Map<string, string>();
  const groupBoundsByKey = new Map<string, { x: number; y: number; width: number; height: number }>();
  const groupKeys: string[] = [];

  const makeTableNode = (t: TableDef, pos: { x: number; y: number }): Node<ErAnyNodeData> => {
    const fq = formatTableId(t.id);
    const { mode, rowsLabel } = buildRowsLabel(tableConfigById.get(fq), config);
    const dsColor = t.id.dataSource ? dataSourceColor(dsIndexMap.get(t.id.dataSource) ?? 0) : 'indigo';
    const ruleChips = ruleChipsById.get(fq) ?? [];
    const expanded = expandedSet.has(fq);
    const hasRuleStrip = showRulesOverlay && ruleChips.length > 0;
    const cardHeight = cardHeights.get(fq) ?? estimateCardHeight(t, expanded, hasRuleStrip);
    const isHub = starHubIds.has(fq);
    return {
      id: fq,
      type: 'dbTable',
      draggable: true,
      position: pos,
      width: ER_CARD_WIDTH,
      height: cardHeight,
      handles: buildPrecomputedNodeHandles(t, direction, expanded, hasRuleStrip, cardHeight),
      data: {
        table: t,
        dsColor,
        isMultiDs,
        rowsLabel,
        mode,
        isSelected: selectedTable === fq || inspectTableId === fq,
        dimmed: false,
        direction,
        pkSet: new Set(t.primaryKeyColumns.map((c) => c.toUpperCase())),
        fkSet: new Set(t.foreignKeys.flatMap((fk) => fk.sourceColumns.map((c) => c.toUpperCase()))),
        connectedColSet: connectedColsByTable.get(fq) ?? new Set<string>(),
        highlightedColSet: new Set<string>(),
        ruleChips,
        showRulesOverlay,
        expanded,
        canEdit,
        cardHeight,
        isStarHub: isHub,
        starHubRefCount: isHub ? (visibleChildren.get(fq)?.length ?? 0) : undefined,
        hubWiresExpanded: isHub ? expandedHubWires.has(fq) : undefined,
        onToggleHubWires: isHub ? onToggleHubWires : undefined,
        portalStubsByCol: portalStubsByTable.get(fq),
        hiddenPortalStubCount: hiddenStubCountByTable.get(fq) ?? 0,
        onPortalJump,
        onToggleExpand,
        onColumnClick,
      } satisfies TableNodeData,
    };
  };

  if (!useCompound) {
    const memberIds = tables.map((t) => formatTableId(t.id));
    const ranks = assignRanksWithSinkPull(memberIds, nonHubParents, nonHubChildren, deferredEdges);
    const byRank = new Map<number, string[]>();
    for (const id of memberIds) {
      const r = ranks.get(id) ?? 0;
      const list = byRank.get(r) ?? [];
      list.push(id);
      byRank.set(r, list);
    }
    orderRanksByMedian(byRank, nonHubParents, nonHubChildren, 4);
    const placed = layoutGroupInternals(memberIds, byRank, cardHeights, direction, false);
    for (const t of tables) {
      const fq = formatTableId(t.id);
      const pos = placed.localPos.get(fq) ?? { x: 40, y: 40 };
      const node = makeTableNode(t, { x: pos.x + 20, y: pos.y + 20 });
      nodeById.set(fq, node);
      builtNodes.push(node);
    }
  } else {
    const standaloneIds: string[] = [];
    const regularIds: string[] = [];
    for (const t of tables) {
      const id = formatTableId(t.id);
      if (starHubIds.has(id)) continue;
      if ((visibleParents.get(id)?.length ?? 0) + (visibleChildren.get(id)?.length ?? 0) === 0) standaloneIds.push(id);
      else regularIds.push(id);
    }
    const schemaLabelOf = (t: TableDef) =>
      isMultiDs ? `${t.id.dataSource ?? 'default'} · ${t.id.schema ?? 'default'}` : (t.id.schema ?? 'default');
    const distinctSchemas = new Set(regularIds.map((id) => schemaLabelOf(tableById.get(id)!)));
    const rawGroups = new Map<string, { label: string; color: string; members: string[] }>();
    if (distinctSchemas.size >= 2) {
      for (const id of regularIds) {
        const t = tableById.get(id);
        if (!t) continue;
        const label = schemaLabelOf(t);
        const key = `schema:${label}`;
        const existing = rawGroups.get(key);
        if (existing) existing.members.push(id);
        else {
          const color = t.id.dataSource ? dataSourceColor(dsIndexMap.get(t.id.dataSource) ?? 0) : 'indigo';
          rawGroups.set(key, { label, color, members: [id] });
        }
      }
    } else {
      const comps = computeWeakComponents(regularIds, nonHubParents, nonHubChildren);
      const smallPod: string[] = [];
      comps.forEach((comp, idx) => {
        if (comp.length <= 4 && comps.length > 3) smallPod.push(...comp);
        else rawGroups.set(`domain:${idx + 1}`, { label: `Domain ${idx + 1}`, color: 'indigo', members: comp });
      });
      if (smallPod.length > 0)
        rawGroups.set('domain:shared', { label: 'Shared Lookups', color: 'teal', members: smallPod });
    }

    const placedGroups: PlacedGroup[] = [];
    const pushGroup = (
      key: string,
      label: string,
      accentColor: string,
      members: string[],
      isStandaloneTray = false,
      isHubLane = false
    ) => {
      for (const id of members) groupKeyByTable.set(id, key);
      const memberSet = new Set(members);
      let externalFkCount = 0;
      for (const id of members) {
        for (const p of visibleParents.get(id) ?? []) if (!memberSet.has(p)) externalFkCount++;
        for (const c of visibleChildren.get(id) ?? []) if (!memberSet.has(c)) externalFkCount++;
      }
      const collapsed = collapsedGroups.has(key);
      if (collapsed) {
        placedGroups.push({
          key,
          label,
          accentColor,
          tableCount: members.length,
          externalFkCount,
          isStandaloneTray,
          isHubLane,
          collapsed: true,
          width: ER_SUPER_NODE_WIDTH,
          height: ER_SUPER_NODE_HEIGHT,
          localPos: new Map(),
          memberIds: members,
        });
        return;
      }
      const layout =
        isStandaloneTray || isHubLane
          ? layoutStandaloneTray(members, cardHeights)
          : (() => {
              const ranks = assignRanksWithSinkPull(members, nonHubParents, nonHubChildren, deferredEdges);
              const byRank = new Map<number, string[]>();
              for (const id of members) {
                const r = ranks.get(id) ?? 0;
                const arr = byRank.get(r) ?? [];
                arr.push(id);
                byRank.set(r, arr);
              }
              orderRanksByMedian(byRank, nonHubParents, nonHubChildren, 6);
              return layoutGroupInternals(members, byRank, cardHeights, direction, true);
            })();
      placedGroups.push({
        key,
        label,
        subtitle: isHubLane ? 'Portal stubs hide global wires at rest' : undefined,
        accentColor,
        tableCount: members.length,
        externalFkCount,
        isStandaloneTray,
        isHubLane,
        collapsed: false,
        width: layout.width,
        height: layout.height,
        localPos: layout.localPos,
        memberIds: members,
      });
    };

    if (starHubIds.size > 0) pushGroup('__hubs__', 'Global Star Hubs', 'orange', Array.from(starHubIds), false, true);
    for (const [key, grp] of Array.from(rawGroups.entries()).sort(
      (a, b) => b[1].members.length - a[1].members.length
    )) {
      pushGroup(key, grp.label, grp.color, grp.members);
    }
    if (standaloneIds.length > 0)
      pushGroup('__standalone__', 'Standalone / Unlinked Tables', 'gray', standaloneIds, true, false);

    const macroPos = packGroupsSkyline(placedGroups);
    for (const g of placedGroups) {
      const origin = macroPos.get(g.key) ?? { x: 40, y: 40 };
      groupKeys.push(g.key);
      groupBoundsByKey.set(g.key, { x: origin.x, y: origin.y, width: g.width, height: g.height });
      const superHandles: NodeHandle[] = g.collapsed
        ? [
            {
              id: 'tbl:L',
              x: 0,
              y: ER_SUPER_NODE_HEIGHT / 2,
              position: Position.Left,
              type: 'source',
              width: 8,
              height: 8,
            },
            {
              id: 'tbl:L',
              x: 0,
              y: ER_SUPER_NODE_HEIGHT / 2,
              position: Position.Left,
              type: 'target',
              width: 8,
              height: 8,
            },
            {
              id: 'tbl:R',
              x: ER_SUPER_NODE_WIDTH - 8,
              y: ER_SUPER_NODE_HEIGHT / 2,
              position: Position.Right,
              type: 'source',
              width: 8,
              height: 8,
            },
            {
              id: 'tbl:R',
              x: ER_SUPER_NODE_WIDTH - 8,
              y: ER_SUPER_NODE_HEIGHT / 2,
              position: Position.Right,
              type: 'target',
              width: 8,
              height: 8,
            },
          ]
        : [];
      const groupNode: Node<ErAnyNodeData> = {
        id: g.key,
        type: 'erSchemaGroup',
        position: origin,
        width: g.width,
        height: g.height,
        handles: superHandles,
        draggable: false,
        selectable: false,
        focusable: false,
        zIndex: -1,
        data: {
          groupKey: g.key,
          label: g.label,
          subtitle: g.subtitle,
          accentColor: g.accentColor,
          tableCount: g.tableCount,
          externalFkCount: g.externalFkCount,
          collapsed: g.collapsed,
          isStandaloneTray: g.isStandaloneTray,
          isHubLane: g.isHubLane,
          frameWidth: g.width,
          frameHeight: g.height,
          onToggleGroup,
          onFitGroup,
        } satisfies SchemaGroupNodeData,
      };
      nodeById.set(g.key, groupNode);
      builtNodes.push(groupNode);
      if (!g.collapsed) {
        for (const id of g.memberIds) {
          const t = tableById.get(id);
          if (!t) continue;
          const lp = g.localPos.get(id) ?? { x: ER_GROUP_PAD_X, y: ER_GROUP_HEADER_HEIGHT + ER_GROUP_PAD_Y };
          const node = makeTableNode(t, { x: origin.x + lp.x, y: origin.y + lp.y });
          nodeById.set(id, node);
          builtNodes.push(node);
        }
      }
    }
  }

  const builtEdges = buildDagEdges({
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
  });

  return { builtNodes, builtEdges, groupKeys, starHubIds, groupBoundsByKey };
}
