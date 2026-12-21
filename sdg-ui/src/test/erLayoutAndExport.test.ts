import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  applyEdgeHighlightState,
  applyNodeHighlightState,
  buildErDiagramSvg,
  collectRuleChips,
  computeHierarchicalLayout,
  computeHierarchyLevels,
  computeTableGraphMaps,
  downloadErDiagramSvg,
  estimateCardHeight,
  formatDataSourceBadge,
  parseColFromHandle,
  resolveColumnHandle,
  resolveTableConfig,
  summarizeEdgeCardinality,
} from '../components/diagram/erLayoutAndExport';
import type { ColumnDef, ForeignKeyDef, ProjectConfig, SchemaResponse, TableConfig, TableDef } from '../types';

function makeCol(name: string, logicalType: ColumnDef['logicalType'] = 'VARCHAR', nullable = false): ColumnDef {
  return {
    name,
    rawSqlType: logicalType,
    logicalType,
    length: logicalType === 'VARCHAR' ? 50 : null,
    precision: null,
    scale: null,
    nullable,
    defaultExpression: null,
    identity: false,
    computed: false,
    temporal: false,
  };
}

const ACCOUNTS: TableDef = {
  id: { dataSource: 'pg', schema: 'CORE', name: 'ACCOUNTS' },
  columns: [
    makeCol('ACCOUNT_ID', 'BIGINT'),
    makeCol('MANAGER_ID', 'BIGINT', true),
    ...Array.from({ length: 12 }, (_, i) => makeCol(`ATTR_${i + 1}`, 'VARCHAR', true)),
  ],
  primaryKeyColumns: ['ACCOUNT_ID'],
  foreignKeys: [
    {
      name: 'FK_SELF_MGR',
      sourceTable: { dataSource: 'pg', schema: 'CORE', name: 'ACCOUNTS' },
      sourceColumns: ['MANAGER_ID'],
      targetTable: { dataSource: 'pg', schema: 'CORE', name: 'ACCOUNTS' },
      targetColumns: ['ACCOUNT_ID'],
      logical: false,
    },
  ],
  checkConstraints: [],
};

const ORDERS: TableDef = {
  id: { dataSource: 'ora', schema: 'SALES', name: 'ORDERS' },
  columns: [makeCol('ORDER_ID', 'BIGINT'), makeCol('ACCOUNT_ID', 'BIGINT', true), makeCol('TOTAL_AMT', 'DECIMAL')],
  primaryKeyColumns: ['ORDER_ID'],
  foreignKeys: [
    {
      name: 'FK_ORDERS_ACCT',
      sourceTable: { dataSource: 'ora', schema: 'SALES', name: 'ORDERS' },
      sourceColumns: ['ACCOUNT_ID'],
      targetTable: { dataSource: 'pg', schema: 'CORE', name: 'ACCOUNTS' },
      targetColumns: ['ACCOUNT_ID'],
      logical: true,
    },
  ],
  checkConstraints: [],
};

const SCHEMA: SchemaResponse = {
  workspace: 'shop',
  dialect: 'POSTGRESQL',
  dataSources: [
    { id: 'pg', name: 'Postgres Core', dialect: 'POSTGRESQL', ddlFiles: [] },
    { id: 'ora', name: 'Oracle Sales', dialect: 'ORACLE', ddlFiles: [] },
  ],
  tables: [ACCOUNTS, ORDERS],
  plan: {
    insertOrder: [
      { table: ACCOUNTS, mode: 'GENERATE', targetRows: 100 },
      { table: ORDERS, mode: 'GENERATE', targetRows: 300 },
    ],
    deleteOrder: [],
    deferredCycleUpdates: [],
  },
  validationIssues: [],
  diff: null,
};

const CONFIG: ProjectConfig = {
  name: 'shop',
  dialect: 'POSTGRESQL',
  locale: 'en-US',
  seed: 1,
  defaultRows: 100,
  edgeCaseRate: 0.05,
  chunkCommitSize: 1000,
  ddlFiles: [],
  tables: {
    'pg::CORE.ACCOUNTS': {
      mode: 'GENERATE',
      rows: 50,
      columns: {},
      selfRefHierarchy: { maxDepth: 4 },
      parentCardinalityRules: [{ minPerParent: 1, maxPerParent: 3 }],
      lifecycleChain: { steps: [{ name: 'A', minCount: 1, maxCount: 1 }] },
      stateMachine: { stateColumn: 'S', initialState: 'A', states: [{ name: 'A', transitions: [] }] },
      siblingSplits: [{ column: 'X' }],
      scopedForeignKeys: [{ fkColumns: ['A'], matchColumn: 'B', localColumn: 'C' }],
      nonOverlappingRanges: [{ startColumn: 'S', endColumn: 'E' }],
      exclusiveGroups: [{ columns: ['A', 'B'] }],
      logicalUniqueKeys: [{ columns: ['A'] }],
      rowInvariants: [{ expression: 'true' }],
      linkedColumns: [{ columns: ['A', 'B'], correlations: [] }],
      nullGroups: [{ columns: ['A', 'B'] }],
      timeSeriesDrifts: [{ column: 'A' }],
      categoricalDependencies: [{ givenColumns: ['A'], targetColumn: 'B', distributions: {} }],
    },
    'ora::SALES.ORDERS': {
      mode: 'GENERATE',
      minPerParent: 1,
      maxPerParent: 4,
      fkDistribution: 'ZIPF',
      columns: {},
    },
  },
};

describe('erLayoutAndExport', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('parses handles, resolves column handles, table configs, badges, and rule chips', () => {
    expect(parseColFromHandle('col:ACCOUNT_ID:R')).toBe('ACCOUNT_ID');
    expect(parseColFromHandle('tbl:L')).toBeNull();
    expect(parseColFromHandle('col:bad')).toBeNull();

    expect(resolveColumnHandle(ACCOUNTS, 'ACCOUNT_ID', 'R', false)).toBe('col:ACCOUNT_ID:R');
    expect(resolveColumnHandle(ACCOUNTS, 'ATTR_12', 'L', false)).toBe('tbl:L');
    expect(resolveColumnHandle(ACCOUNTS, 'ATTR_12', 'L', true)).toBe('col:ATTR_12:L');
    expect(resolveColumnHandle(undefined, 'ACCOUNT_ID', 'L', false)).toBe('tbl:L');

    expect(resolveTableConfig(ACCOUNTS, CONFIG)?.rows).toBe(50);
    expect(collectRuleChips(undefined)).toEqual([]);
    expect(collectRuleChips(CONFIG.tables?.['pg::CORE.ACCOUNTS'])).toHaveLength(14);
    expect(formatDataSourceBadge('Postgres Core', 'Postgres')).toBe('Postgres Core');
    expect(formatDataSourceBadge('Core', 'PostgreSQL')).toBe('Core (PostgreSQL)');
    expect(estimateCardHeight(ACCOUNTS, false, true)).toBeGreaterThan(estimateCardHeight(ORDERS, false, false));
    expect(estimateCardHeight(ACCOUNTS, true, false)).toBeGreaterThan(estimateCardHeight(ACCOUNTS, false, false));
  });

  it('summarizes edge cardinality across self-ref, lifecycle, state machine, conditional, fixed, and nullable FKs', () => {
    const fk: ForeignKeyDef = ORDERS.foreignKeys[0];
    const localFk: ForeignKeyDef = { ...fk, sourceTable: ACCOUNTS.id, targetTable: ACCOUNTS.id, logical: false };
    expect(
      summarizeEdgeCardinality(
        ACCOUNTS,
        { mode: 'GENERATE', columns: {}, selfRefHierarchy: { maxDepth: 3 } },
        localFk,
        true
      )
    ).toBe('tree ≤ 3');
    expect(summarizeEdgeCardinality(ACCOUNTS, undefined, localFk, true)).toBe('self-ref');
    expect(
      summarizeEdgeCardinality(
        ORDERS,
        { mode: 'GENERATE', columns: {}, lifecycleChain: { steps: [{ name: 'S', minCount: 1, maxCount: 1 }] } },
        fk,
        false
      )
    ).toBe('1 : chain · mapped');
    expect(
      summarizeEdgeCardinality(
        ORDERS,
        {
          mode: 'GENERATE',
          columns: {},
          stateMachine: { stateColumn: 'S', initialState: 'A', states: [{ name: 'A', transitions: [] }] },
        },
        fk,
        false
      )
    ).toBe('1 : flow · mapped');
    expect(
      summarizeEdgeCardinality(
        ORDERS,
        { mode: 'GENERATE', columns: {}, parentCardinalityRules: [{ minPerParent: 2, maxPerParent: 6 }] },
        fk,
        false
      )
    ).toBe('1 : 2–6 · mapped');
    expect(
      summarizeEdgeCardinality(ORDERS, { mode: 'GENERATE', columns: {}, minPerParent: 3, maxPerParent: 3 }, fk, false)
    ).toBe('1 : 3 · mapped');
    expect(
      summarizeEdgeCardinality(ORDERS, { mode: 'GENERATE', columns: {}, minPerParent: 1, maxPerParent: 4 }, fk, false)
    ).toBe('1 : 1–4 · mapped');
    expect(summarizeEdgeCardinality(ORDERS, undefined, fk, false)).toBe('0..1 : N · mapped');
    expect(summarizeEdgeCardinality(ACCOUNTS, undefined, localFk, false)).toBe('1 : N');
  });

  it('computes hierarchy levels (including cycles), graph maps, LR/TD layouts, highlights, and SVG export', () => {
    // Include cyclic pair to cover visiting-cycle guard
    const cycA: TableDef = {
      ...ORDERS,
      id: { dataSource: null, schema: null, name: 'A' },
      foreignKeys: [{ ...ORDERS.foreignKeys[0], targetTable: { dataSource: null, schema: null, name: 'B' } }],
    };
    const cycB: TableDef = {
      ...ORDERS,
      id: { dataSource: null, schema: null, name: 'B' },
      foreignKeys: [{ ...ORDERS.foreignKeys[0], targetTable: { dataSource: null, schema: null, name: 'A' } }],
    };
    const cycLevels = computeHierarchyLevels([cycA, cycB]);
    expect(cycLevels.size).toBe(2);

    const { neighborsByTable, connectedColsByTable } = computeTableGraphMaps(SCHEMA.tables);
    expect(neighborsByTable.get('pg::CORE.ACCOUNTS')?.has('ora::SALES.ORDERS')).toBe(true);
    expect(connectedColsByTable.get('ora::SALES.ORDERS')?.has('ACCOUNT_ID')).toBe(true);

    const tableById = new Map<string, TableDef>([
      ['pg::CORE.ACCOUNTS', ACCOUNTS],
      ['ora::SALES.ORDERS', ORDERS],
    ]);
    const dsIndexMap = new Map([
      ['pg', 0],
      ['ora', 1],
    ]);
    const visible = new Set(['pg::CORE.ACCOUNTS', 'ora::SALES.ORDERS']);

    const lr = computeHierarchicalLayout({
      schema: SCHEMA,
      config: CONFIG,
      direction: 'LR',
      expandedSet: new Set(['pg::CORE.ACCOUNTS']),
      visibleTableIdSet: visible,
      selectedTable: 'pg::CORE.ACCOUNTS',
      inspectTableId: null,
      isMultiDs: true,
      dsIndexMap,
      isDark: true,
      connectedColsByTable,
      tableById,
      showRulesOverlay: true,
      showColumnLabels: true,
      canEdit: true,
      onToggleExpand: vi.fn(),
      onColumnClick: vi.fn(),
    });
    expect(lr.builtNodes).toHaveLength(2);
    expect(lr.builtEdges).toHaveLength(2);

    const td = computeHierarchicalLayout({
      schema: { ...SCHEMA, plan: undefined as unknown as SchemaResponse['plan'] },
      config: {
        ...CONFIG,
        tables: {
          'pg::CORE.ACCOUNTS': { mode: 'SKIP', columns: {} } as TableConfig,
          'ora::SALES.ORDERS': { mode: 'SEED_FILE', columns: {} } as TableConfig,
        },
      },
      direction: 'TD',
      expandedSet: new Set(),
      visibleTableIdSet: visible,
      selectedTable: null,
      inspectTableId: 'ora::SALES.ORDERS',
      isMultiDs: false,
      dsIndexMap,
      isDark: false,
      connectedColsByTable,
      tableById,
      showRulesOverlay: false,
      showColumnLabels: false,
      canEdit: false,
      onToggleExpand: vi.fn(),
      onColumnClick: vi.fn(),
    });
    expect(td.builtNodes[0].data.rowsLabel).toBe('Skipped');
    expect(td.builtNodes[1].data.rowsLabel).toBe('CSV Seed');

    const edgeMeta = lr.builtEdges[1].data!;
    const hlNodesByEdge = applyNodeHighlightState(lr.builtNodes, {
      hoveredId: null,
      hoveredEdgeMeta: edgeMeta,
      inspectEdgeMeta: null,
      selectedTable: null,
      inspectTableId: null,
      neighborsByTable,
      expandedTables: new Set(),
      showRulesOverlay: true,
    });
    expect(hlNodesByEdge[0].data.highlightedColSet.has('ACCOUNT_ID')).toBe(true);

    const hlNodesByNode = applyNodeHighlightState(lr.builtNodes, {
      hoveredId: 'ora::SALES.ORDERS',
      hoveredEdgeMeta: null,
      inspectEdgeMeta: null,
      selectedTable: 'ora::SALES.ORDERS',
      inspectTableId: null,
      neighborsByTable,
      expandedTables: new Set(),
      showRulesOverlay: true,
    });
    expect(hlNodesByNode[1].data.isSelected).toBe(true);

    const hlEdges = applyEdgeHighlightState(lr.builtEdges, {
      hoveredId: 'pg::CORE.ACCOUNTS',
      hoveredEdgeId: lr.builtEdges[1].id,
      inspectEdgeMeta: edgeMeta,
      expandedTables: new Set(['pg::CORE.ACCOUNTS']),
      tableById,
      showColumnLabels: false,
    });
    expect(hlEdges[1].zIndex).toBe(40);
    expect(hlEdges[0].style?.opacity).toBe(0.14);

    // SVG export
    expect(buildErDiagramSvg([], [], 'LR')).toBeNull();
    const svgLr = buildErDiagramSvg(lr.builtNodes, lr.builtEdges, 'LR');
    expect(svgLr).toContain('<svg');
    expect(svgLr).toContain('ACCOUNTS');
    const svgTd = buildErDiagramSvg(td.builtNodes, td.builtEdges, 'TD');
    expect(svgTd).toContain('ORDERS');

    const createUrl = vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:mock');
    const revokeUrl = vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {});
    const clickSpy = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {});
    downloadErDiagramSvg('shop', lr.builtNodes, lr.builtEdges, 'LR');
    expect(createUrl).toHaveBeenCalledTimes(1);
    expect(clickSpy).toHaveBeenCalledTimes(1);
    expect(revokeUrl).toHaveBeenCalledWith('blob:mock');
    downloadErDiagramSvg('shop', [], [], 'LR');
    expect(createUrl).toHaveBeenCalledTimes(1);
  });
});
