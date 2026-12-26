import { MantineProvider } from '@mantine/core';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { useState } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api';
import type { LivePreviewLaunchContext } from '../components/preview/LivePreviewDrawer';
import { RunPanel } from '../components/RunPanel';
import { queryKeys } from '../queryClient';
import type { RunStatusResponse, TableDef, ValidationIssue } from '../types';

class MockEventSource {
  static instances: MockEventSource[] = [];
  readonly url: string;
  closed = false;
  onerror: ((ev: Event) => void) | null = null;
  private listeners = new Map<string, ((ev: MessageEvent) => void)[]>();

  constructor(url: string) {
    this.url = url;
    MockEventSource.instances.push(this);
  }

  addEventListener(type: string, cb: (ev: MessageEvent) => void) {
    const existing = this.listeners.get(type) ?? [];
    existing.push(cb);
    this.listeners.set(type, existing);
  }

  emitStatus(payload: RunStatusResponse) {
    const event = { data: JSON.stringify(payload) } as MessageEvent;
    for (const cb of this.listeners.get('status') ?? []) {
      cb(event);
    }
  }

  close() {
    this.closed = true;
  }
}

const SAMPLE_TABLE: TableDef = {
  id: { dataSource: null, schema: 'CORE', name: 'ORDERS' },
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

const COMPLETED_RUN: RunStatusResponse = {
  runId: 'run-prev-1',
  workspace: 'orders-demo',
  status: 'COMPLETED',
  formats: ['SQL'],
  startedAt: '2026-01-01T10:00:00Z',
  finishedAt: '2026-01-01T10:00:03Z',
  currentTable: null,
  rowsEmitted: 250,
  exportedFiles: ['orders.sql'],
  hasManifest: false,
  error: null,
  qualityReport: {
    projectName: 'orders-demo',
    seed: 42,
    durationMs: 1200,
    totalRowsGenerated: 250,
    rowsPerSecond: 208,
    allForeignKeysVerified: true,
    tables: [
      {
        table: 'CORE.ORDERS',
        mode: 'GENERATE',
        rowsGenerated: 250,
        deferredUpdates: 0,
        scenarioCounts: {},
      },
    ],
  },
};

function renderRunPanel(options: { validationIssues?: ValidationIssue[]; canRun?: boolean } = {}) {
  const queryClient = new QueryClient({
    defaultOptions: {
      queries: {
        retry: false,
        gcTime: 0,
      },
    },
  });

  render(
    <QueryClientProvider client={queryClient}>
      <MantineProvider env="test">
        <RunPanel
          workspace="orders-demo"
          defaultSeed={42}
          dataSources={[]}
          tables={[SAMPLE_TABLE]}
          canRun={options.canRun ?? true}
          canEdit
          validationIssues={options.validationIssues ?? []}
        />
      </MantineProvider>
    </QueryClientProvider>
  );

  return { queryClient };
}

describe('RunPanel with React Query and SSE run streaming', () => {
  beforeEach(() => {
    MockEventSource.instances = [];
    vi.stubGlobal('EventSource', MockEventSource as unknown as typeof EventSource);
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  it('loads run history via React Query, streams SSE progress updates, and invalidates on terminal state', async () => {
    const user = userEvent.setup();
    const listSpy = vi.spyOn(api, 'listWorkspaceRuns').mockResolvedValue([COMPLETED_RUN]);

    const runningRun: RunStatusResponse = {
      ...COMPLETED_RUN,
      runId: 'run-live-2',
      status: 'RUNNING',
      currentTable: 'CORE.ORDERS',
      rowsEmitted: 12,
      finishedAt: null,
      qualityReport: null,
    };
    const startSpy = vi.spyOn(api, 'startGeneration').mockResolvedValue(runningRun);

    const { queryClient } = renderRunPanel();
    const invalidateSpy = vi.spyOn(queryClient, 'invalidateQueries');

    expect(await screen.findByText('run-prev-1')).toBeVisible();
    expect(listSpy).toHaveBeenCalledWith('orders-demo');

    await user.click(screen.getByRole('button', { name: 'Run Generator' }));
    expect(startSpy).toHaveBeenCalledTimes(1);

    expect(await screen.findByText('Generating CORE.ORDERS...')).toBeVisible();
    expect(MockEventSource.instances).toHaveLength(1);
    expect(MockEventSource.instances[0].url).toBe('/api/v1/runs/run-live-2/events');

    const finishedRun: RunStatusResponse = {
      ...runningRun,
      status: 'COMPLETED',
      currentTable: null,
      rowsEmitted: 400,
      finishedAt: '2026-01-01T10:05:00Z',
    };

    act(() => {
      MockEventSource.instances[0].emitStatus(finishedRun);
    });

    await waitFor(() => {
      expect(MockEventSource.instances[0].closed).toBe(true);
      expect(invalidateSpy).toHaveBeenCalledWith({ queryKey: queryKeys.projectRuns('orders-demo') });
    });
  });

  it('supports cancelling an active running job and blocks launch when ERROR validation issues exist', async () => {
    const user = userEvent.setup();
    const activeRun: RunStatusResponse = {
      ...COMPLETED_RUN,
      runId: 'run-active-3',
      status: 'RUNNING',
      currentTable: 'CORE.ORDERS',
      rowsEmitted: 50,
      finishedAt: null,
      qualityReport: null,
    };
    const cancellingRun: RunStatusResponse = { ...activeRun, status: 'CANCELLING' };
    vi.spyOn(api, 'listWorkspaceRuns').mockResolvedValueOnce([activeRun]).mockResolvedValue([cancellingRun]);
    const cancelSpy = vi.spyOn(api, 'cancelRun').mockResolvedValue(cancellingRun);

    const blockingIssue: ValidationIssue = {
      severity: 'ERROR',
      code: 'CONFLICT',
      table: 'CORE.ORDERS',
      column: 'ORDER_ID',
      ruleType: 'COLUMN_RULE',
      message: 'Conflicting column rule',
      precedenceNote: null,
      quickFix: null,
    };

    renderRunPanel({ validationIssues: [blockingIssue] });

    const runBtn = await screen.findByRole('button', { name: 'Run Generator' });
    expect(runBtn).toBeDisabled();

    const cancelBtn = await screen.findByRole('button', { name: 'Cancel' });
    await user.click(cancelBtn);

    expect(cancelSpy).toHaveBeenCalledWith('run-active-3');
    expect(await screen.findByText('Cancelling run...')).toBeVisible();
  });

  it('syncs active Project Scope preview context to a stateful parent without infinite re-renders', async () => {
    vi.spyOn(api, 'listWorkspaceRuns').mockResolvedValue([]);
    let renderCount = 0;
    let latestCtx: LivePreviewLaunchContext | null = null;

    function StatefulHost() {
      renderCount += 1;
      const [ctx, setCtx] = useState<LivePreviewLaunchContext | null>(null);
      latestCtx = ctx;
      return (
        <RunPanel
          workspace="orders-demo"
          defaultSeed={2026}
          dataSources={[]}
          tables={[SAMPLE_TABLE]}
          projectTables={['CORE.ORDERS']}
          onPreviewContextChange={setCtx}
        />
      );
    }

    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false, gcTime: 0 } } });
    render(
      <QueryClientProvider client={queryClient}>
        <MantineProvider env="test">
          <StatefulHost />
        </MantineProvider>
      </QueryClientProvider>
    );

    await waitFor(() => {
      expect(latestCtx?.subsetTables).toEqual(['CORE.ORDERS']);
      expect(latestCtx?.seed).toBe(2026);
    });
    expect(renderCount).toBeLessThan(10);
  });

  it('forwards onOpenColumnInspector from FidelityHistogramPanel through RunPanel', async () => {
    const user = userEvent.setup();
    const onOpenColumnInspector = vi.fn();
    vi.spyOn(api, 'listWorkspaceRuns').mockResolvedValue([
      {
        ...COMPLETED_RUN,
        qualityReport: {
          ...COMPLETED_RUN.qualityReport!,
          statisticalFidelity: {
            overallScorePct: 95.0,
            columnCurves: [
              {
                table: 'CORE.ORDERS',
                column: 'AMOUNT',
                distribution: 'LOG_NORMAL',
                sampleCount: 250,
                targetMedian: 50,
                observedMedian: 51,
                targetP10: 15,
                observedP10: 16,
                targetP90: 175,
                observedP90: 178,
                ksDistance: 0.03,
                fidelityScorePct: 95.0,
                status: 'PASS',
              },
            ],
            correlations: [],
            diagnostics: [],
          },
        },
      },
    ]);

    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false, gcTime: 0 } } });
    render(
      <QueryClientProvider client={queryClient}>
        <MantineProvider env="test">
          <RunPanel
            workspace="orders-demo"
            defaultSeed={42}
            dataSources={[]}
            tables={[SAMPLE_TABLE]}
            onOpenColumnInspector={onOpenColumnInspector}
          />
        </MantineProvider>
      </QueryClientProvider>
    );

    const colTrigger = await screen.findByRole('button', { name: 'CORE.ORDERS.AMOUNT' });
    await user.click(colTrigger);
    await user.click(screen.getByRole('button', { name: /Open Column Inspector/i }));
    expect(onOpenColumnInspector).toHaveBeenCalledWith('CORE.ORDERS', 'AMOUNT');
  });
});
