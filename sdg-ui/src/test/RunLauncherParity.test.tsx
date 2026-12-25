import { MantineProvider } from '@mantine/core';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api';
import { RunPanel } from '../components/RunPanel';
import type { DataSourceConfig, RunStatusResponse, TableDef } from '../types';

class MockEventSource {
  readonly url: string;
  closed = false;
  onerror: ((ev: Event) => void) | null = null;

  constructor(url: string) {
    this.url = url;
  }

  addEventListener() {
    // no-op for launcher payload tests
  }

  close() {
    this.closed = true;
  }
}

const SAMPLE_TABLE: TableDef = {
  id: { dataSource: 'pg', schema: 'CORE', name: 'ORDERS' },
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
  ],
  primaryKeyColumns: ['ORDER_ID'],
  foreignKeys: [],
  checkConstraints: [],
};

const SAMPLE_DATASOURCE: DataSourceConfig = {
  id: 'pg',
  name: 'Primary Postgres',
  dialect: 'POSTGRESQL',
  ddlFiles: ['schema.sql'],
  jdbcUrl: 'jdbc:postgresql://qa-db:5432/orders_qa',
};

const STARTED_RUN: RunStatusResponse = {
  runId: 'run-parity-1',
  workspace: 'orders-demo',
  status: 'RUNNING',
  formats: ['SQL', 'PARQUET', 'JDBC'],
  startedAt: '2026-01-01T10:00:00Z',
  finishedAt: null,
  currentTable: 'CORE.ORDERS',
  rowsEmitted: 0,
  exportedFiles: [],
  hasManifest: false,
  error: null,
  qualityReport: null,
};

function renderRunPanel() {
  const queryClient = new QueryClient({
    defaultOptions: {
      queries: { retry: false, gcTime: 0 },
    },
  });

  return render(
    <QueryClientProvider client={queryClient}>
      <MantineProvider env="test">
        <RunPanel
          workspace="orders-demo"
          defaultSeed={42}
          dataSources={[SAMPLE_DATASOURCE]}
          tables={[SAMPLE_TABLE]}
          canRun
          canEdit
        />
      </MantineProvider>
    </QueryClientProvider>
  );
}

describe('RunLauncher execution parity options', () => {
  beforeEach(() => {
    window.sessionStorage.clear();
    vi.stubGlobal('EventSource', MockEventSource as unknown as typeof EventSource);
    vi.spyOn(api, 'listWorkspaceRuns').mockResolvedValue([]);
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  it('keeps Engine & Parquet Options collapsed by default with zero extra fields sent', async () => {
    const user = userEvent.setup();
    const startSpy = vi.spyOn(api, 'startGeneration').mockResolvedValue(STARTED_RUN);

    renderRunPanel();

    const toggle = screen.getByRole('button', { name: /Engine & Parquet Options/i });
    expect(toggle).toHaveAttribute('aria-expanded', 'false');
    expect(screen.queryByLabelText('Parallel Workers')).not.toBeInTheDocument();
    expect(screen.queryByLabelText('Parquet Compression')).not.toBeInTheDocument();
    expect(screen.queryByRole('switch', { name: /Parquet Native Logical Types/i })).not.toBeInTheDocument();
    expect(screen.queryByRole('switch', { name: /Skip Rollback Manifest/i })).not.toBeInTheDocument();
    expect(screen.queryByText(/workers|ZSTD|Logical Types|No Manifest/i)).not.toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Run Generator' }));

    expect(startSpy).toHaveBeenCalledTimes(1);
    const [, payload] = startSpy.mock.calls[0];
    expect(payload.workers).toBeUndefined();
    expect(payload.parquetCompression).toBeUndefined();
    expect(payload.parquetLogicalTypes).toBeUndefined();
    expect(payload.noManifest).toBeUndefined();
  });

  it('expands Engine & Parquet Options, shows summary pill, and sends all 4 execution fields in startGeneration', async () => {
    const user = userEvent.setup();
    const startSpy = vi.spyOn(api, 'startGeneration').mockResolvedValue(STARTED_RUN);

    renderRunPanel();

    // Select Parquet and Direct DB (JDBC) formats alongside default SQL
    await user.click(screen.getByText('Parquet'));
    await user.click(screen.getByText('Direct DB (JDBC)'));

    const toggle = screen.getByRole('button', { name: /Engine & Parquet Options/i });
    await user.click(toggle);
    expect(toggle).toHaveAttribute('aria-expanded', 'true');

    // Configure Parallel Workers = 4
    await user.click(screen.getByRole('textbox', { name: 'Parallel Workers' }));
    await user.click(screen.getByRole('option', { name: '4' }));

    // Configure Parquet Compression = ZSTD
    await user.click(screen.getByRole('textbox', { name: 'Parquet Compression' }));
    await user.click(screen.getByRole('option', { name: 'ZSTD' }));

    // Enable Parquet Native Logical Types and Skip Rollback Manifest
    await user.click(screen.getByRole('switch', { name: /Parquet Native Logical Types/i }));
    await user.click(screen.getByRole('switch', { name: /Skip Rollback Manifest/i }));

    // Collapse again and confirm calm 1-line summary pill stays visible
    await user.click(toggle);
    expect(toggle).toHaveAttribute('aria-expanded', 'false');
    expect(screen.getByText('4 workers · ZSTD · Logical Types · No Manifest')).toBeVisible();
    expect(screen.queryByRole('switch', { name: /Skip Rollback Manifest/i })).not.toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Run Generator' }));

    expect(startSpy).toHaveBeenCalledTimes(1);
    expect(startSpy).toHaveBeenCalledWith(
      'orders-demo',
      expect.objectContaining({
        formats: expect.arrayContaining(['SQL', 'PARQUET', 'JDBC']),
        workers: 4,
        parquetCompression: 'ZSTD',
        parquetLogicalTypes: true,
        noManifest: true,
      })
    );
  });

  it('formats singular worker summary and clears payload overrides when reset to defaults', async () => {
    const user = userEvent.setup();
    const startSpy = vi.spyOn(api, 'startGeneration').mockResolvedValue(STARTED_RUN);

    renderRunPanel();

    const toggle = screen.getByRole('button', { name: /Engine & Parquet Options/i });
    await user.click(toggle);

    await user.click(screen.getByRole('textbox', { name: 'Parallel Workers' }));
    await user.click(screen.getByRole('option', { name: '1 (Single-threaded)' }));
    expect(screen.getByText('1 worker')).toBeVisible();

    // Reset back to Auto (0)
    await user.click(screen.getByRole('textbox', { name: 'Parallel Workers' }));
    await user.click(screen.getByRole('option', { name: 'Auto (0)' }));
    expect(screen.queryByText('1 worker')).not.toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Run Generator' }));

    expect(startSpy).toHaveBeenCalledTimes(1);
    const [, payload] = startSpy.mock.calls[0];
    expect(payload.workers).toBeUndefined();
    expect(payload.parquetCompression).toBeUndefined();
    expect(payload.parquetLogicalTypes).toBeUndefined();
    expect(payload.noManifest).toBeUndefined();
  });
});
