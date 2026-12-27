import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api';
import {
  buildSampleViewSql,
  normalizeImportedViewSql,
  predicateStatusBadge,
} from '../components/modals/viewSynthesisHelpers';
import type { TableDef } from '../types';
import {
  formatCellValue,
  nextRandomSeed,
  serializeRowsToCsv,
  serializeRowsToJson,
  truncateCellText,
} from '../utils/previewTableHelpers';

function jsonResponse(body: unknown, status = 200, headers: Record<string, string> = {}) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'content-type': 'application/json', ...headers },
  });
}

describe('studioFeaturesApi', () => {
  const fetchMock = vi.fn<typeof fetch>();

  beforeEach(() => {
    vi.stubGlobal('fetch', fetchMock);
    fetchMock.mockReset();
    document.cookie = 'XSRF-TOKEN=csrf-tok-99; path=/';
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    document.cookie = 'XSRF-TOKEN=; expires=Thu, 01 Jan 1970 00:00:00 GMT; path=/';
  });

  it('calls POST /preview/live with encoded project name, CSRF token, and default body', async () => {
    fetchMock.mockResolvedValueOnce(
      jsonResponse({
        seed: 42,
        durationMs: 18,
        timedOut: false,
        warnings: [],
        tables: [],
        assertions: [],
        totalInvariantsChecked: 1,
        totalInvariantViolations: 0,
      })
    );

    const res = await api.livePreview('acme/billing 1');
    expect(res.durationMs).toBe(18);
    expect(fetchMock).toHaveBeenCalledTimes(1);
    const [url, init] = fetchMock.mock.calls[0];
    expect(url).toBe('/api/v1/projects/acme%2Fbilling%201/preview/live');
    expect(init?.method).toBe('POST');
    expect(new Headers(init?.headers).get('X-XSRF-TOKEN')).toBe('csrf-tok-99');
    expect(init?.body).toBe('{}');
  });

  it('calls POST /views/analyze and /views/introspect-live with JSON payloads', async () => {
    fetchMock.mockResolvedValueOnce(
      jsonResponse({
        viewName: 'v_orders',
        applyMode: 'MERGE_PROJECT_RULES',
        baseTables: ['CORE.ORDERS'],
        requiredParentTables: [],
        unmappedTables: [],
        joins: [],
        projections: [],
        predicates: [],
        groupByColumns: [],
        warnings: [],
        validationIssues: [],
        appliedRuleSummaries: ['ORDERS.STATUS -> ENUM'],
        compiledConfig: {
          name: 'shop',
          dialect: 'POSTGRESQL',
          seed: 42,
          defaultRows: 100,
          edgeCaseRate: 0,
          chunkCommitSize: 1000,
          ddlFiles: [],
          tables: {},
        },
        previewColumns: ['ID'],
        previewViewRows: [{ ID: 1 }],
        matchedRows: 1,
        evaluatedRows: 1,
        previewBaseTableRows: {},
      })
    );
    const analyzed = await api.analyzeSqlView('shop', {
      viewSql: 'SELECT * FROM orders',
      applyMode: 'MERGE_PROJECT_RULES',
    });
    expect(analyzed.viewName).toBe('v_orders');
    expect(fetchMock.mock.calls[0][0]).toBe('/api/v1/projects/shop/views/analyze');

    fetchMock.mockResolvedValueOnce(
      jsonResponse({
        views: [{ schema: 'public', name: 'v_orders', qualifiedName: 'public.v_orders', definitionSql: 'SELECT 1' }],
        warnings: [],
      })
    );
    const introspected = await api.introspectLiveViews('shop', {
      jdbcUrl: 'jdbc:postgresql://db:5432/shop',
      username: 'ro',
      passwordRef: 'env:SDG_DB_PASS',
    });
    expect(introspected.views).toHaveLength(1);
    expect(fetchMock.mock.calls[1][0]).toBe('/api/v1/projects/shop/views/introspect-live');
  });

  it('calls POST /target-schema/plan, /target-schema/apply, and propagates RFC 9457 errors', async () => {
    fetchMock.mockResolvedValueOnce(
      jsonResponse({
        dialect: 'POSTGRESQL',
        mode: 'CREATE_MISSING',
        destructive: false,
        deferForeignKeys: true,
        targetDatabaseToken: 'qa_db',
        tables: [],
        dropStatements: [],
        schemaStatements: [],
        createTableStatements: ['CREATE TABLE orders (id BIGINT)'],
        foreignKeyStatements: [],
        warnings: [],
      })
    );
    const plan = await api.planTargetSchema('shop', { jdbcUrl: 'jdbc:postgresql://qa:5432/qa_db' });
    expect(plan.targetDatabaseToken).toBe('qa_db');
    expect(fetchMock.mock.calls[0][0]).toBe('/api/v1/projects/shop/target-schema/plan');

    fetchMock.mockResolvedValueOnce(
      jsonResponse({
        dialect: 'POSTGRESQL',
        mode: 'CREATE_MISSING',
        schemasCreated: 1,
        tablesDropped: 0,
        tablesCreated: 2,
        foreignKeysAdded: 1,
        tablesSkippedExisting: 0,
        executedStatements: ['CREATE TABLE orders (id BIGINT)'],
        warnings: [],
        durationMs: 42,
      })
    );
    const applied = await api.applyTargetSchema('shop', {
      jdbcUrl: 'jdbc:postgresql://qa:5432/qa_db',
      mode: 'CREATE_MISSING',
      applyForeignKeysNow: true,
    });
    expect(applied.tablesCreated).toBe(2);
    expect(fetchMock.mock.calls[1][0]).toBe('/api/v1/projects/shop/target-schema/apply');

    fetchMock.mockResolvedValueOnce(
      jsonResponse({ title: 'Forbidden', status: 403, detail: 'Protected host blocked' }, 403, {
        'content-type': 'application/problem+json',
      })
    );
    await expect(api.applyTargetSchema('shop', { jdbcUrl: 'jdbc:postgresql://prod-db:5432/app' })).rejects.toThrow(
      'Protected host blocked'
    );
  });

  it('calls POST /preview/micro, POST /runs/plan-shards, and GET /runs/{runId}/parquet-preview', async () => {
    fetchMock.mockResolvedValueOnce(
      jsonResponse({
        focusTable: 'CORE.ORDERS',
        seed: 42,
        durationMs: 12,
        columns: ['ID', 'AMOUNT'],
        columnHighlights: [],
        beforeRows: [{ ID: 1, AMOUNT: 10 }],
        afterRows: [{ ID: 1, AMOUNT: 99 }],
        changedColumns: ['AMOUNT'],
        violations: [],
        assertions: [],
        warnings: [],
      })
    );
    const micro = await api.microPreview('shop', { focusTable: 'CORE.ORDERS', rows: 5 });
    expect(micro.changedColumns).toEqual(['AMOUNT']);
    expect(fetchMock.mock.calls[0][0]).toBe('/api/v1/projects/shop/preview/micro');

    fetchMock.mockResolvedValueOnce(
      jsonResponse({
        mode: 'COMPONENT',
        shardCount: 4,
        phase: 'ALL',
        totalEstimatedRows: 1000,
        skewRatio: 1.15,
        shards: [{ shardIndex: 0, tableCount: 2, estimatedRows: 300, weightPct: 30, assignedTables: ['A', 'B'] }],
        helmValuesYaml: 'shardedJob:\n  shardCount: 4\n',
        warnings: [],
      })
    );
    const plan = await api.planShards('shop', { shardCount: 4, mode: 'COMPONENT', phase: 'ALL' });
    expect(plan.skewRatio).toBe(1.15);
    expect(fetchMock.mock.calls[1][0]).toBe('/api/v1/projects/shop/runs/plan-shards');

    fetchMock.mockResolvedValueOnce(
      jsonResponse({
        runId: 'run-1',
        file: 'orders.parquet',
        totalRows: 500,
        rowGroupCount: 1,
        codec: 'SNAPPY',
        schema: [{ name: 'ID', type: 'INT64', nullable: false }],
        rows: [{ ID: 1 }],
      })
    );
    const pq = await api.previewParquetArtifact('run-1', 'orders.parquet', 100);
    expect(pq.codec).toBe('SNAPPY');
    expect(fetchMock.mock.calls[2][0]).toBe('/api/v1/runs/run-1/parquet-preview?file=orders.parquet&limit=100');

    fetchMock.mockResolvedValueOnce(
      jsonResponse({
        matched: true,
        summary: 'Set ORDERS.AMOUNT min=10 max=500',
        ruleKind: 'COLUMN_RULE',
        targetTable: 'CORE.ORDERS',
        targetColumns: ['AMOUNT'],
        candidateConfig: {
          name: 'shop',
          dialect: 'POSTGRESQL',
          seed: 42,
          defaultRows: 100,
          edgeCaseRate: 0,
          chunkCommitSize: 1000,
          ddlFiles: [],
          tables: {},
        },
        candidateYaml: 'name: shop\n',
        patchYaml: 'tables: {}\n',
        issues: [],
        confidence: 0.9,
        warnings: [],
      })
    );
    const compiled = await api.compileRule('shop', { prompt: 'orders.amount between 10 and 500' });
    expect(compiled.matched).toBe(true);
    expect(fetchMock.mock.calls[3][0]).toBe('/api/v1/projects/shop/rules/compile');
  });
});

describe('previewTableHelpers & viewSynthesisHelpers', () => {
  it('formats cell values, truncates safely, serializes CSV/JSON, and shuffles seed', () => {
    expect(formatCellValue(null)).toBe('');
    expect(formatCellValue(undefined)).toBe('');
    expect(formatCellValue(123)).toBe('123');
    expect(formatCellValue({ a: 1 })).toBe('{"a":1}');
    const circular: Record<string, unknown> = {};
    circular.self = circular;
    expect(formatCellValue(circular)).toBe('[object Object]');

    expect(truncateCellText('short', 10)).toEqual({ display: 'short', truncated: false });
    expect(truncateCellText('12345678901', 6)).toEqual({ display: '12345…', truncated: true });

    const csv = serializeRowsToCsv(
      ['ID', 'NOTE'],
      [
        { ID: 1, NOTE: 'plain' },
        { ID: 2, NOTE: 'has, "quotes"\nand newline' },
      ]
    );
    expect(csv).toBe('ID,NOTE\n1,plain\n2,"has, ""quotes""\nand newline"');
    expect(serializeRowsToJson([{ ID: 1 }])).toContain('"ID": 1');

    const next = nextRandomSeed(42);
    expect(next).not.toBe(42);
    expect(next).toBeGreaterThan(0);
  });

  it('builds sample view SQL for empty, single-table, and FK parent-child schemas and normalizes view definitions', () => {
    expect(buildSampleViewSql([])).toContain('CREATE VIEW v_sample_data');

    const singleTable: TableDef = {
      id: { dataSource: null, schema: 'CORE', name: 'METRICS' },
      columns: [
        {
          name: 'ID',
          rawSqlType: 'BIGINT',
          logicalType: 'BIGINT',
          length: null,
          precision: 19,
          scale: 0,
          nullable: false,
          defaultExpression: null,
          identity: true,
          computed: false,
          temporal: false,
        },
        {
          name: 'SCORE',
          rawSqlType: 'INTEGER',
          logicalType: 'INTEGER',
          length: null,
          precision: 10,
          scale: 0,
          nullable: true,
          defaultExpression: null,
          identity: false,
          computed: false,
          temporal: false,
        },
      ],
      primaryKeyColumns: ['ID'],
      foreignKeys: [],
      checkConstraints: [],
    };
    const singleSql = buildSampleViewSql([singleTable]);
    expect(singleSql).toContain('FROM CORE.METRICS t');
    expect(singleSql).toContain('t.SCORE >= 50');

    const childTable: TableDef = {
      id: { dataSource: null, schema: 'CORE', name: 'EVENTS' },
      columns: [
        { ...singleTable.columns[0], name: 'EVENT_ID' },
        { ...singleTable.columns[0], name: 'METRIC_ID', identity: false },
        { ...singleTable.columns[0], name: 'STATUS', rawSqlType: 'VARCHAR', logicalType: 'VARCHAR', identity: false },
      ],
      primaryKeyColumns: ['EVENT_ID'],
      foreignKeys: [
        {
          name: 'FK_EV',
          sourceTable: { dataSource: null, schema: 'CORE', name: 'EVENTS' },
          sourceColumns: ['METRIC_ID'],
          targetTable: { dataSource: null, schema: 'CORE', name: 'METRICS' },
          targetColumns: ['ID'],
          logical: false,
        },
      ],
      checkConstraints: [],
    };
    const joinedSql = buildSampleViewSql([singleTable, childTable]);
    expect(joinedSql).toContain('JOIN CORE.METRICS p ON c.METRIC_ID = p.ID');
    expect(joinedSql).toContain("c.STATUS IN ('ACTIVE', 'OPEN')");

    expect(predicateStatusBadge('ENFORCED').color).toBe('teal');
    expect(predicateStatusBadge('APPROXIMATED').color).toBe('orange');
    expect(predicateStatusBadge('UNSUPPORTED_MANUAL').color).toBe('gray');

    expect(normalizeImportedViewSql('public.v1', 'SELECT * FROM t')).toBe('CREATE VIEW public.v1 AS\nSELECT * FROM t');
    expect(normalizeImportedViewSql('public.v1', 'CREATE OR REPLACE VIEW v1 AS SELECT 1')).toBe(
      'CREATE OR REPLACE VIEW v1 AS SELECT 1'
    );
  });
});
