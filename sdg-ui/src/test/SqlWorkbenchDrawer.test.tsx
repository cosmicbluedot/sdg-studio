import { MantineProvider } from '@mantine/core';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
  applyPromotedGateToConfig,
  assignArtifactViewNames,
  buildArtifactDownloadUrl,
  buildRegisterViewSql,
  deriveViewName,
  LARGE_REMOTE_ARTIFACT_BYTES,
  validateSqlForRemoteSize,
} from '../components/runs/sqlWorkbenchHelpers';
import type { ProjectConfig, RunStatusResponse, TableDef } from '../types';

const mockRunner = {
  registerLocalFile: vi.fn().mockResolvedValue(undefined),
  registerRemoteArtifact: vi.fn().mockResolvedValue({
    virtualName: 'run_1_orders.parquet',
    sizeBytes: 4096,
    mode: 'RANGE_CACHE_BUFFER',
  }),
  dropFile: vi.fn().mockResolvedValue(undefined),
  exec: vi.fn().mockResolvedValue(undefined),
  queryRows: vi.fn().mockResolvedValue({
    columns: ['column_name', 'column_type'],
    rows: [
      { column_name: 'ORDER_ID', column_type: 'BIGINT' },
      { column_name: 'AMOUNT', column_type: 'DOUBLE' },
    ],
  }),
  queryPaged: vi.fn(),
  terminate: vi.fn().mockResolvedValue(undefined),
};

const terminateSpy = vi.fn().mockResolvedValue(undefined);

vi.mock('../wasm/duckdbWorkerClient', () => ({
  getDuckDbWorkerClient: () => mockRunner,
  terminateDuckDbWorker: () => terminateSpy(),
}));

import { SqlWorkbenchDrawer } from '../components/runs/SqlWorkbenchDrawer';

const BASE_CONFIG: ProjectConfig = {
  name: 'shop',
  dialect: 'POSTGRESQL',
  seed: 42,
  defaultRows: 100,
  edgeCaseRate: 0.05,
  chunkCommitSize: 1000,
  ddlFiles: ['schema.sql'],
  tables: {},
};

const TABLES: TableDef[] = [
  {
    id: { dataSource: null, schema: 'PUBLIC', name: 'ORDERS' },
    columns: [
      {
        name: 'ORDER_ID',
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
        name: 'AMOUNT',
        rawSqlType: 'DECIMAL(12,2)',
        logicalType: 'DECIMAL',
        length: null,
        precision: 12,
        scale: 2,
        nullable: false,
        defaultExpression: null,
        identity: false,
        computed: false,
        temporal: false,
      },
    ],
    primaryKeyColumns: ['ORDER_ID'],
    foreignKeys: [],
    checkConstraints: [],
  },
];

const SAMPLE_RUN: RunStatusResponse = {
  runId: 'run-wb-1',
  workspace: 'shop',
  status: 'COMPLETED',
  startedAt: '2026-03-01T00:00:00Z',
  finishedAt: '2026-03-01T00:00:05Z',
  formats: ['PARQUET', 'CSV'],
  currentTable: null,
  rowsEmitted: 300,
  exportedFiles: ['orders.parquet', 'orders.csv'],
  fileDetails: [
    { path: 'orders.parquet', category: 'PARQUET', sizeBytes: 4096 },
    { path: 'orders.csv', category: 'CSV', sizeBytes: 2048 },
  ],
  hasManifest: false,
  qualityReport: null,
  error: null,
};

describe('sqlWorkbenchHelpers & SqlWorkbenchDrawer', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    mockRunner.registerRemoteArtifact.mockResolvedValue({
      virtualName: 'run_1_orders.parquet',
      sizeBytes: 4096,
      mode: 'RANGE_CACHE_BUFFER',
    });
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('validates remote >250 MB SELECT * guards while allowing LIMIT <= 1000 and projections', () => {
    expect(deriveViewName('dir/orders-2026.parquet')).toBe('orders_2026');
    expect(deriveViewName('123.csv')).toBe('t_123');
    const disambiguated = assignArtifactViewNames(['orders.parquet', 'orders.csv', 'dir/orders.parquet', 'items.csv']);
    expect(disambiguated.get('orders.parquet')).toBe('orders');
    expect(disambiguated.get('orders.csv')).toBe('orders_csv');
    expect(disambiguated.get('dir/orders.parquet')).toBe('orders_parquet');
    expect(disambiguated.get('items.csv')).toBe('items');
    expect(buildArtifactDownloadUrl('run-1', 'sub/orders.parquet')).toBe('/api/v1/runs/run-1/files/sub/orders.parquet');
    expect(buildRegisterViewSql('orders', 'v_orders', 'orders.parquet')).toContain('read_parquet');
    const csvViewSql = buildRegisterViewSql('orders', 'v_orders', 'orders.csv');
    expect(csvViewSql).toContain('read_csv_auto');
    expect(csvViewSql).toContain('header=true');

    const over = LARGE_REMOTE_ARTIFACT_BYTES + 1;
    expect(validateSqlForRemoteSize('SELECT * FROM orders', over).allowed).toBe(false);
    expect(validateSqlForRemoteSize('SELECT * FROM orders LIMIT 5000', over).allowed).toBe(false);
    expect(validateSqlForRemoteSize('SELECT * FROM orders LIMIT 200', over).allowed).toBe(true);
    expect(validateSqlForRemoteSize('SELECT * FROM orders LIMIT 1000', over).allowed).toBe(true);
    expect(validateSqlForRemoteSize('SELECT COUNT(*) FROM orders', over).allowed).toBe(true);
    expect(validateSqlForRemoteSize('SELECT ORDER_ID, AMOUNT FROM orders', over).allowed).toBe(true);
    expect(validateSqlForRemoteSize('   ', 100).allowed).toBe(false);
  });

  it('maps promoted metrics 1:1 into AssertionConfig and ROW_PREDICATE BusinessInvariantConfig', () => {
    const withMinRows = applyPromotedGateToConfig(BASE_CONFIG, {
      kind: 'ASSERTION_ROW_RANGE',
      name: 'min_orders',
      table: 'PUBLIC.ORDERS',
      minRows: 100,
    });
    expect(withMinRows.assertions).toEqual([{ name: 'min_orders', table: 'PUBLIC.ORDERS', minRows: 100 }]);

    const withNullRate = applyPromotedGateToConfig(withMinRows, {
      kind: 'ASSERTION_MAX_NULL_RATE',
      name: 'amt_nulls',
      table: 'PUBLIC.ORDERS',
      column: 'AMOUNT',
      maxNullRate: 0.01,
    });
    expect(withNullRate.assertions).toHaveLength(2);
    expect(withNullRate.assertions?.[1]).toEqual({
      name: 'amt_nulls',
      table: 'PUBLIC.ORDERS',
      column: 'AMOUNT',
      maxNullRate: 0.01,
    });

    const withDistinct = applyPromotedGateToConfig(withNullRate, {
      kind: 'ASSERTION_MIN_DISTINCT',
      name: 'ord_distinct',
      table: 'PUBLIC.ORDERS',
      column: 'ORDER_ID',
      minDistinct: 50,
    });
    expect(withDistinct.assertions?.[2].minDistinct).toBe(50);

    const withInvariant = applyPromotedGateToConfig(withDistinct, {
      kind: 'ROW_PREDICATE',
      name: 'pos_amount',
      table: 'PUBLIC.ORDERS',
      expression: 'AMOUNT >= 0',
    });
    expect(withInvariant.invariants).toEqual([
      {
        name: 'pos_amount',
        type: 'ROW_PREDICATE',
        table: 'PUBLIC.ORDERS',
        expression: 'AMOUNT >= 0',
      },
    ]);
  });

  it('runs SQL queries with 200-row paged cursor, promotes metric to Quality Gate, handles alerts, and terminates on close', async () => {
    const user = userEvent.setup();
    const onUpdateDraft = vi.fn();
    const onClose = vi.fn();

    const nextPageSpy = vi.fn().mockResolvedValue({
      rows: [{ ORDER_ID: 201, AMOUNT: 99.5 }],
      hasMore: false,
      totalFetched: 2,
    });
    mockRunner.queryPaged.mockResolvedValueOnce({
      columns: ['ORDER_ID', 'AMOUNT'],
      rows: [{ ORDER_ID: 1, AMOUNT: 42.25 }],
      hasMore: true,
      totalFetched: 1,
      nextPage: nextPageSpy,
      close: vi.fn().mockResolvedValue(undefined),
    });

    const { rerender } = render(
      <MantineProvider env="test">
        <SqlWorkbenchDrawer
          opened
          run={SAMPLE_RUN}
          initialFilePath="orders.parquet"
          tables={TABLES}
          draftConfig={BASE_CONFIG}
          onUpdateDraftConfig={onUpdateDraft}
          canEdit
          onClose={onClose}
        />
      </MantineProvider>
    );

    expect(await screen.findByText('SQL Workbench')).toBeVisible();
    await user.click(screen.getByRole('button', { name: /Run Query/i }));

    await waitFor(() => expect(mockRunner.queryPaged).toHaveBeenCalledTimes(1));
    expect(await screen.findByText('42.25')).toBeVisible();

    await user.click(screen.getByRole('button', { name: /Load next 200 rows/i }));
    await waitFor(() => expect(nextPageSpy).toHaveBeenCalledTimes(1));
    expect(await screen.findByText('99.5')).toBeVisible();

    // Promote Metric to Quality Gate
    await user.click(screen.getByRole('button', { name: /Promote Metric to Quality Gate/i }));
    await user.click(screen.getByRole('button', { name: /Add Gate to Project Draft/i }));
    expect(onUpdateDraft).toHaveBeenCalledWith(
      expect.objectContaining({
        assertions: [expect.objectContaining({ table: 'PUBLIC.ORDERS', minRows: 1 })],
      })
    );

    // Alt+R / Alt+E focus shortcuts + query error role="alert"
    mockRunner.queryPaged.mockRejectedValueOnce(new Error('Binder Error: column missing'));
    await user.click(screen.getByRole('button', { name: /Run Query/i }));
    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent(/Binder Error: column missing/i);
    fireEvent.keyDown(alert, { key: 'e', altKey: true });
    expect(document.activeElement).toBe(alert);

    // Closing drawer terminates worker
    rerender(
      <MantineProvider env="test">
        <SqlWorkbenchDrawer
          opened={false}
          run={SAMPLE_RUN}
          initialFilePath="orders.parquet"
          tables={TABLES}
          draftConfig={BASE_CONFIG}
          onUpdateDraftConfig={onUpdateDraft}
          canEdit
          onClose={onClose}
        />
      </MantineProvider>
    );
    await waitFor(() => expect(terminateSpy).toHaveBeenCalled());
  });

  it('re-registers views on the respawned worker after a 15s watchdog timeout while the drawer remains open', async () => {
    const user = userEvent.setup();
    mockRunner.queryPaged
      .mockResolvedValueOnce({
        columns: ['ORDER_ID', 'AMOUNT'],
        rows: [{ ORDER_ID: 1, AMOUNT: 10.0 }],
        hasMore: false,
        totalFetched: 1,
        nextPage: vi.fn(),
        close: vi.fn().mockResolvedValue(undefined),
      })
      .mockRejectedValueOnce(
        new Error('DuckDB query timed out after 15 seconds. Worker was terminated and will respawn on next run.')
      )
      .mockResolvedValueOnce({
        columns: ['ORDER_ID', 'AMOUNT'],
        rows: [{ ORDER_ID: 2, AMOUNT: 20.0 }],
        hasMore: false,
        totalFetched: 1,
        nextPage: vi.fn(),
        close: vi.fn().mockResolvedValue(undefined),
      });

    render(
      <MantineProvider env="test">
        <SqlWorkbenchDrawer
          opened
          run={SAMPLE_RUN}
          initialFilePath="orders.parquet"
          tables={TABLES}
          draftConfig={BASE_CONFIG}
          onUpdateDraftConfig={vi.fn()}
          canEdit
          onClose={vi.fn()}
        />
      </MantineProvider>
    );

    expect(await screen.findByText('SQL Workbench')).toBeVisible();

    // Query 1 registers the 2 artifact views (orders.parquet + orders.csv)
    await user.click(screen.getByRole('button', { name: /Run Query/i }));
    await waitFor(() => expect(mockRunner.queryPaged).toHaveBeenCalledTimes(1));
    const initialExecCalls = mockRunner.exec.mock.calls.length;
    expect(initialExecCalls).toBeGreaterThanOrEqual(1);

    // Query 2 hits the 15s watchdog timeout, which hard-kills the worker and wipes its in-memory views
    await user.click(screen.getByRole('button', { name: /Run Query/i }));
    expect(await screen.findByRole('alert')).toHaveTextContent(/timed out after 15 seconds/i);

    // Query 3 runs on the respawned worker; views MUST be re-created on the fresh DuckDB instance
    await user.click(screen.getByRole('button', { name: /Run Query/i }));
    await waitFor(() => expect(mockRunner.queryPaged).toHaveBeenCalledTimes(3));
    expect(mockRunner.exec.mock.calls.length).toBeGreaterThan(initialExecCalls);
  });
});
