import { describe, expect, it } from 'vitest';
import { computeCompoundErDagLayout } from '../components/diagram/erDagLayoutEngine';
import { buildErGraphIndex, computeLineageCone } from '../components/diagram/erGraphIndex';
import type { TableNodeData } from '../components/diagram/erGraphMetrics';
import { type ColumnDef, formatTableId, type ProjectConfig, type SchemaResponse, type TableDef } from '../types';

function makeCol(name: string, logicalType: ColumnDef['logicalType'] = 'BIGINT', nullable = false): ColumnDef {
  return {
    name,
    rawSqlType: logicalType,
    logicalType,
    length: logicalType === 'VARCHAR' ? 40 : null,
    precision: null,
    scale: null,
    nullable,
    defaultExpression: null,
    identity: false,
    computed: false,
    temporal: false,
  };
}

function buildSynthetic500ErpSchema(): { schema: SchemaResponse; config: ProjectConfig } {
  const schemas = ['erp_core', 'erp_billing', 'erp_catalog', 'erp_hr'];
  const tables: TableDef[] = [];

  // Star Hub: erp_core.tenants referenced by 60 child tables
  const tenants: TableDef = {
    id: { dataSource: 'pg', schema: 'erp_core', name: 'tenants' },
    columns: [makeCol('id'), makeCol('name', 'VARCHAR')],
    primaryKeyColumns: ['id'],
    foreignKeys: [],
    checkConstraints: [],
  };
  tables.push(tenants);

  for (let i = 1; i < 500; i++) {
    const schemaName = schemas[i % schemas.length];
    const name = `tbl_${String(i).padStart(3, '0')}`;
    const fks: TableDef['foreignKeys'] = [];
    if (i <= 60) {
      fks.push({
        name: `fk_${name}_tenant`,
        sourceTable: { dataSource: 'pg', schema: schemaName, name },
        sourceColumns: ['tenant_id'],
        targetTable: tenants.id,
        targetColumns: ['id'],
        logical: false,
      });
    }
    if (i > 20 && i < 420) {
      const parentIdx = Math.max(1, i - 4);
      const pSchema = schemas[parentIdx % schemas.length];
      const pName = `tbl_${String(parentIdx).padStart(3, '0')}`;
      fks.push({
        name: `fk_${name}_parent`,
        sourceTable: { dataSource: 'pg', schema: schemaName, name },
        sourceColumns: ['parent_id'],
        targetTable: { dataSource: 'pg', schema: pSchema, name: pName },
        targetColumns: ['id'],
        logical: false,
      });
    }
    tables.push({
      id: { dataSource: 'pg', schema: schemaName, name },
      columns: [makeCol('id'), makeCol('tenant_id'), makeCol('parent_id', 'BIGINT', true), makeCol('code', 'VARCHAR')],
      primaryKeyColumns: ['id'],
      foreignKeys: fks,
      checkConstraints: [],
    });
  }

  return {
    schema: {
      workspace: 'erp-500-test',
      dialect: 'POSTGRESQL',
      dataSources: [{ id: 'pg', name: 'PG', dialect: 'POSTGRESQL', ddlFiles: [] }],
      tables,
      plan: { insertOrder: [], deleteOrder: [], deferredCycleUpdates: [] },
      validationIssues: [],
      diff: null,
    },
    config: {
      name: 'erp-500-test',
      dialect: 'POSTGRESQL',
      locale: 'en-US',
      seed: 1,
      defaultRows: 100,
      edgeCaseRate: 0,
      chunkCommitSize: 1000,
      ddlFiles: [],
      tables: {},
    },
  };
}

describe('erDagLayoutEngine & erGraphIndex (500-table compound ER-DAG)', () => {
  it('lays out 500 tables with Star-Hub portal stubs, bounded aspect ratio, deterministic handles, and group collapse', () => {
    const { schema, config } = buildSynthetic500ErpSchema();
    const index = buildErGraphIndex(schema.tables);
    expect(index.starHubIds.has('pg::erp_core.tenants')).toBe(true);

    const visibleIds = new Set(schema.tables.map((t) => formatTableId(t.id)));
    const start = performance.now();
    const result = computeCompoundErDagLayout({
      schema,
      config,
      direction: 'LR',
      expandedSet: new Set(),
      visibleTableIdSet: visibleIds,
      selectedTable: null,
      inspectTableId: null,
      isMultiDs: false,
      dsIndexMap: new Map([['pg', 0]]),
      isDark: true,
      connectedColsByTable: index.connectedColsByTable,
      tableById: index.tableById,
      showRulesOverlay: true,
      showColumnLabels: false,
      canEdit: true,
      enableCompoundFrames: true,
      collapsedGroups: new Set(),
      expandedHubWires: new Set(),
      onToggleExpand: () => {},
      onColumnClick: () => {},
    });
    const elapsedMs = performance.now() - start;
    // Generous ceiling accounts for V8 coverage instrumentation overhead on 2-vCPU CI runners (~45ms uninstrumented).
    expect(elapsedMs).toBeLessThan(1500);

    const tableNodes = result.builtNodes.filter((n) => n.type === 'dbTable');
    const groupNodes = result.builtNodes.filter((n) => n.type === 'erSchemaGroup');
    expect(tableNodes).toHaveLength(500);
    expect(groupNodes.length).toBeGreaterThanOrEqual(4);

    // Every dbTable node has deterministic width, height, and pre-populated handles (stops Frame-0 mount storm)
    for (const n of tableNodes) {
      expect(n.width).toBe(288);
      expect((n.height ?? 0) > 80).toBe(true);
      expect((n.handles?.length ?? 0) > 0).toBe(true);
    }

    // Aspect ratio is packed into a 2D skyline canvas (no >20,000px skyscraper wall)
    let maxY = 0;
    for (const n of result.builtNodes) maxY = Math.max(maxY, n.position.y + (n.height ?? 0));
    expect(maxY).toBeLessThan(20_000);

    // Children of tenants receive ← tenants.id portal stubs and suppressed hub wires
    const firstChild = tableNodes.find((n) => n.id === 'pg::erp_billing.tbl_001');
    const childData = firstChild?.data as TableNodeData | undefined;
    expect(childData?.portalStubsByCol?.get('TENANT_ID')?.[0]?.hubShortLabel).toBe('tenants.id');
    const suppressedHubEdges = result.builtEdges.filter((e) => e.data?.isSuppressedHubEdge);
    expect(suppressedHubEdges.length).toBe(60);

    // Collapsing a schema group folds its tables into 1 Super-Node with aggregated meta-edges
    const collapsed = computeCompoundErDagLayout({
      schema,
      config,
      direction: 'LR',
      expandedSet: new Set(),
      visibleTableIdSet: visibleIds,
      selectedTable: null,
      inspectTableId: null,
      isMultiDs: false,
      dsIndexMap: new Map([['pg', 0]]),
      isDark: true,
      connectedColsByTable: index.connectedColsByTable,
      tableById: index.tableById,
      showRulesOverlay: true,
      showColumnLabels: false,
      canEdit: true,
      enableCompoundFrames: true,
      collapsedGroups: new Set(['schema:erp_billing']),
      expandedHubWires: new Set(),
      onToggleExpand: () => {},
      onColumnClick: () => {},
    });
    const collapsedTables = collapsed.builtNodes.filter((n) => n.type === 'dbTable');
    expect(collapsedTables.length).toBeLessThan(500);
    expect(collapsed.builtEdges.some((e) => e.data?.isMetaEdge)).toBe(true);
  });

  it('computes directional Dual-BFS lineage cones without pulling lateral siblings through a Star Hub', () => {
    const { schema } = buildSynthetic500ErpSchema();
    const index = buildErGraphIndex(schema.tables);
    const cone = computeLineageCone(index, 'pg::erp_billing.tbl_001', 1);
    expect(cone.has('pg::erp_billing.tbl_001')).toBe(true);
    expect(cone.has('pg::erp_core.tenants')).toBe(true);
    // Lateral sibling tbl_002 shares tenant_id -> MUST NOT be pulled into tbl_001's cone
    expect(cone.has('pg::erp_catalog.tbl_002')).toBe(false);
    expect(cone.size).toBeLessThan(10);
  });
});
