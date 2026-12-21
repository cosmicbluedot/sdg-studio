import { useState } from 'react';
import { MantineProvider } from '@mantine/core';
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api';
import { CopyMaskView } from '../components/CopyMaskView';
import type {
  CopyMaskDryRunPreview,
  DataSourceConfig,
  MaskStrategy,
  ProjectConfig,
  RunStatusResponse,
  TableDef,
} from '../types';

class MockEventSource {
  static instances: MockEventSource[] = [];
  url: string;
  listeners: Record<string, ((ev: MessageEvent) => void)[]> = {};
  onerror: (() => void) | null = null;
  closed = false;

  constructor(url: string) {
    this.url = url;
    MockEventSource.instances.push(this);
  }

  addEventListener(type: string, fn: (ev: MessageEvent) => void) {
    this.listeners[type] = [...(this.listeners[type] ?? []), fn];
  }

  emitStatus(payload: RunStatusResponse) {
    const ev = { data: JSON.stringify(payload) } as MessageEvent;
    for (const fn of this.listeners.status ?? []) fn(ev);
  }

  close() {
    this.closed = true;
  }
}

const DATA_SOURCES: DataSourceConfig[] = [
  { id: 'pg', name: 'Postgres Prod', dialect: 'POSTGRESQL', jdbcUrl: 'jdbc:postgresql://src:5432/app', ddlFiles: [] },
  { id: 'mysql', name: 'MySQL Aux', dialect: 'MYSQL', jdbcUrl: 'jdbc:mysql://aux:3306/app', ddlFiles: [] },
];

const CUSTOMERS: TableDef = {
  id: { dataSource: 'pg', schema: 'CORE', name: 'CUSTOMERS' },
  columns: [
    {
      name: 'CUSTOMER_ID',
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
      name: 'EMAIL',
      rawSqlType: 'VARCHAR',
      logicalType: 'VARCHAR',
      length: 120,
      precision: null,
      scale: null,
      nullable: false,
      defaultExpression: null,
      identity: false,
      computed: false,
      temporal: false,
    },
    {
      name: 'CARD_NUM',
      rawSqlType: 'VARCHAR',
      logicalType: 'VARCHAR',
      length: 20,
      precision: null,
      scale: null,
      nullable: true,
      defaultExpression: null,
      identity: false,
      computed: false,
      temporal: false,
    },
    {
      name: 'UPDATED_AT',
      rawSqlType: 'TIMESTAMP',
      logicalType: 'TIMESTAMP',
      length: null,
      precision: null,
      scale: null,
      nullable: false,
      defaultExpression: null,
      identity: false,
      computed: false,
      temporal: true,
    },
  ],
  primaryKeyColumns: ['CUSTOMER_ID'],
  foreignKeys: [],
  checkConstraints: [],
};

const ORDERS: TableDef = {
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
    {
      name: 'CUSTOMER_ID',
      rawSqlType: 'BIGINT',
      logicalType: 'BIGINT',
      length: null,
      precision: 19,
      scale: 0,
      nullable: false,
      defaultExpression: null,
      identity: false,
      computed: false,
      temporal: false,
    },
  ],
  primaryKeyColumns: ['ORDER_ID'],
  foreignKeys: [
    {
      name: 'FK_ORDERS_CUST',
      sourceTable: { dataSource: 'pg', schema: 'CORE', name: 'ORDERS' },
      sourceColumns: ['CUSTOMER_ID'],
      targetTable: { dataSource: 'pg', schema: 'CORE', name: 'CUSTOMERS' },
      targetColumns: ['CUSTOMER_ID'],
      logical: false,
    },
  ],
  checkConstraints: [],
};

const BASE_CONFIG: ProjectConfig = {
  name: 'billing',
  dialect: 'POSTGRESQL',
  locale: 'en-US',
  seed: 42,
  defaultRows: 100,
  edgeCaseRate: 0.05,
  chunkCommitSize: 1000,
  ddlFiles: [],
  projectTables: ['pg::CORE.ORDERS'],
  tables: {},
  masking: {
    fkMode: 'FK_COHERENT',
    preserveSourceIds: true,
    defaultMaxRowsPerTable: 5000,
    batchCommitSize: 2000,
    parallelism: 4,
    includedTables: [],
    tables: {
      'pg::CORE.CUSTOMERS': { EMAIL: 'EMAIL' },
    },
  },
};

function Harness({
  initialConfig = BASE_CONFIG,
  canRun = true,
  canEditPolicy = true,
  savedMaskingTables = {},
  onSaveConfig = vi.fn().mockResolvedValue(undefined),
  onRevertConfig = vi.fn(),
  onRunCreated = vi.fn(),
}: {
  initialConfig?: ProjectConfig;
  canRun?: boolean;
  canEditPolicy?: boolean;
  savedMaskingTables?: Record<string, Record<string, MaskStrategy>>;
  onSaveConfig?: (c: ProjectConfig) => Promise<void>;
  onRevertConfig?: () => void;
  onRunCreated?: () => void;
}) {
  const [cfg, setCfg] = useState(initialConfig);
  const [dirty, setDirty] = useState(false);
  return (
    <MantineProvider env="test">
      <CopyMaskView
        workspace="billing"
        dataSources={DATA_SOURCES}
        tables={[CUSTOMERS, ORDERS]}
        config={cfg}
        savedMaskingTables={savedMaskingTables}
        isDirty={dirty}
        canEditPolicy={canEditPolicy}
        canRun={canRun}
        onConfigChange={(next) => {
          setCfg(next);
          setDirty(true);
        }}
        onSaveConfig={onSaveConfig}
        onRevertConfig={onRevertConfig}
        onRunCreated={onRunCreated}
      />
    </MantineProvider>
  );
}

describe('CopyMaskView', () => {
  const origEventSource = globalThis.EventSource;

  beforeEach(() => {
    window.sessionStorage.clear();
    MockEventSource.instances = [];
    globalThis.EventSource = MockEventSource as unknown as typeof EventSource;
  });

  afterEach(() => {
    globalThis.EventSource = origEventSource;
    vi.restoreAllMocks();
  });

  it('renders read-only saved PII masking policy when canRun is false', () => {
    const { rerender } = render(<Harness canRun={false} canEditPolicy={false} />);
    expect(screen.getByText('Saved PII Masking Policy (Read-Only)')).toBeVisible();
    expect(screen.getAllByText('EMAIL').length).toBeGreaterThanOrEqual(2);

    rerender(
      <MantineProvider env="test">
        <CopyMaskView
          workspace="empty-ws"
          dataSources={[]}
          tables={[]}
          config={{ ...BASE_CONFIG, masking: { tables: {} } }}
          isDirty={false}
          canRun={false}
          canEditPolicy={false}
          onConfigChange={vi.fn()}
          onSaveConfig={vi.fn().mockResolvedValue(undefined)}
          onRevertConfig={vi.fn()}
        />
      </MantineProvider>
    );
    expect(screen.getByText(/No PII masking columns are configured/i)).toBeVisible();
  });

  it('configures Step 1 connections, FK modes, scope, and WHERE clauses', async () => {
    const testDbSpy = vi
      .spyOn(api, 'testDb')
      .mockResolvedValueOnce({ connected: true, productName: 'PostgreSQL', productVersion: '16.2' })
      .mockRejectedValueOnce(new Error('Refused'));

    render(<Harness />);

    // Step 1: Connections & Scope
    fireEvent.change(screen.getByLabelText('Target Dev/QA JDBC URL'), {
      target: { value: 'jdbc:mysql://qa:3306/app' },
    });
    expect(screen.getByLabelText(/Allow MySQL LOCAL INFILE/i)).toBeVisible();
    fireEvent.click(screen.getByLabelText(/Allow MySQL LOCAL INFILE/i));
    fireEvent.click(screen.getByLabelText('Allow protected prod host'));
    fireEvent.click(screen.getByLabelText('Allow same Source & Target DB'));

    // Toggle CSV format chip to reveal offline bulk script checkbox
    fireEvent.click(screen.getByText('CSV'));
    fireEvent.click(screen.getByLabelText(/Include offline native bulk loader scripts/i));

    // Test source (ok) and target (error)
    fireEvent.click(screen.getByRole('button', { name: 'Test Source' }));
    expect(await screen.findByText(/Connected: PostgreSQL 16.2/)).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: 'Test Target' }));
    expect(await screen.findByText(/Refused/)).toBeVisible();
    expect(testDbSpy).toHaveBeenCalledTimes(2);

    // Switch FK mode to DISABLE_TARGET_FKS and IGNORE_FKS and back
    fireEvent.click(screen.getByText('Suspend Target FKs'));
    expect(screen.getByLabelText(/Re-validate constraints/i)).toBeVisible();
    fireEvent.click(screen.getByLabelText(/Re-validate constraints/i));
    fireEvent.click(screen.getByText('Ignore FKs'));
    expect(screen.getByText(/without altering target constraints/i)).toBeVisible();
    fireEvent.click(screen.getByText('FK-Coherent Subset'));

    // Toggle All rows switch and WHERE clause filter
    fireEvent.click(screen.getByLabelText('All rows'));
    const whereInput = screen.getByPlaceholderText(/STATUS = 'ACTIVE'/i);
    fireEvent.change(whereInput, { target: { value: "STATUS = 'OPEN'" } });
  });

  it('configures Step 2 PII policy, auto-detect, FPE options, sandbox tester, save, revert, and clear', async () => {
    const detectSpy = vi
      .spyOn(api, 'detectPii')
      .mockResolvedValue([{ table: 'pg::CORE.CUSTOMERS', column: 'CARD_NUM', strategy: 'FPE_CREDIT_CARD' }]);
    const onSave = vi.fn().mockResolvedValue(undefined);
    const onRevert = vi.fn();

    render(<Harness onSaveConfig={onSave} onRevertConfig={onRevert} />);

    // Proceed to Step 2: PII Policy
    fireEvent.click(screen.getByRole('button', { name: /Next: Configure PII Policy/i }));
    expect(await screen.findByText('Per-Table PII Masking Policy')).toBeVisible();

    // Auto-detect PII
    fireEvent.click(screen.getByRole('button', { name: /Auto-Detect PII Columns/i }));
    await waitFor(() => expect(detectSpy).toHaveBeenCalledWith('billing'));

    // Select CUSTOMERS table and configure FPE options popover
    fireEvent.click(screen.getByText('CORE.CUSTOMERS'));
    const fpeBtn = await screen.findByRole('button', { name: /Configure FPE options for CARD_NUM/i });
    fireEvent.click(fpeBtn);
    const tweakInput = await screen.findByLabelText('Shared Tweak / Domain');
    fireEvent.change(tweakInput, { target: { value: 'CARD_TWEAK' } });
    fireEvent.click(await screen.findByRole('button', { name: 'Reset' }));
    fireEvent.click(screen.getByRole('button', { name: /Test this rule/i }));
    expect(await screen.findByText(/Deterministic FPE & Masking Sandbox/i)).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: 'Close' }));

    // Save Policy and Revert buttons
    fireEvent.click(screen.getByRole('button', { name: 'Save Policy' }));
    await waitFor(() => expect(onSave).toHaveBeenCalledTimes(1));
    fireEvent.click(screen.getByRole('button', { name: 'Revert' }));
    expect(onRevert).toHaveBeenCalledTimes(1);

    // Clear Table Masks
    fireEvent.click(screen.getByRole('button', { name: 'Clear Table Masks' }));
  });

  it('runs Step 3 Dry-Run Preview and Step 4 Execution, SSE completion, artifact inspect, and rollback', async () => {
    const previewRes: CopyMaskDryRunPreview = {
      zeroPiiLeakVerified: false,
      fkMode: 'DISABLE_TARGET_FKS',
      targetChecked: true,
      plannedFkStatements: ['SET FOREIGN_KEY_CHECKS=0'],
      tables: [
        {
          table: 'pg::CORE.CUSTOMERS',
          columns: ['CUSTOMER_ID', 'EMAIL', 'CARD_NUM'],
          maskedColumns: ['EMAIL'],
          sourcePreviewed: 1,
          piiLeaksDetected: 0,
          targetTableExists: false,
          targetWarnings: ['Column length mismatch on EMAIL'],
          maskedRows: [{ CUSTOMER_ID: 1, EMAIL: 'm@example.test', CARD_NUM: null }],
        },
      ],
    };
    const previewSpy = vi.spyOn(api, 'previewCopyAndMask').mockResolvedValue(previewRes);

    const runningRun: RunStatusResponse = {
      runId: 'run-cm-1',
      workspace: 'billing',
      status: 'RUNNING',
      startedAt: '2026-01-01T00:00:00Z',
      finishedAt: null,
      formats: ['SQL'],
      currentTable: 'CORE.CUSTOMERS',
      rowsEmitted: 25,
      exportedFiles: [],
      hasManifest: false,
      qualityReport: null,
      error: null,
    };
    const completedRun: RunStatusResponse = {
      ...runningRun,
      status: 'COMPLETED',
      finishedAt: '2026-01-01T00:00:45Z',
      rowsEmitted: 50,
      hasManifest: true,
      exportedFiles: ['customers.sql', 'customers.parquet'],
      postLoadCounts: { 'pg::CORE.CUSTOMERS': 50 },
      copyMaskAudit: {
        totalRowsCopied: 50,
        totalValuesMasked: 50,
        rowsPerSecond: 1200,
        parallelismUsed: 4,
        durationMs: 45,
        piiLeakChecksFailed: 0,
        fkMode: 'FK_COHERENT',
        rowsByTable: { 'pg::CORE.CUSTOMERS': 50 },
        maskedColumns: ['CORE.CUSTOMERS.EMAIL'],
        warnings: [],
      },
    };
    const startSpy = vi.spyOn(api, 'startCopyAndMask').mockResolvedValue(runningRun);
    const rollbackSpy = vi
      .spyOn(api, 'rollbackRun')
      .mockResolvedValue({ runId: 'run-cm-1', totalDeleted: 50, deletedByTable: {} });
    const longContent = Array.from({ length: 260 }, (_, i) => `INSERT INTO t VALUES (${i});`).join('\n');
    vi.spyOn(globalThis, 'fetch').mockResolvedValue({
      ok: true,
      text: async () => longContent,
    } as Response);

    const onRunCreated = vi.fn();
    render(<Harness onRunCreated={onRunCreated} />);

    // Enter target URL in Step 1 so Step 4 isn't blocked
    fireEvent.change(screen.getByLabelText('Target Dev/QA JDBC URL'), {
      target: { value: 'jdbc:postgresql://qa:5432/app' },
    });

    // Jump straight to Step 3 via Stepper
    fireEvent.click(screen.getByText('3. Dry-Run Preview'));
    fireEvent.click(screen.getByRole('button', { name: /Run Dry-Run Preview/i }));
    await waitFor(() => expect(previewSpy).toHaveBeenCalledTimes(1));

    expect(await screen.findByText('Review Possible PII Echo')).toBeVisible();
    expect(screen.getByText('Missing on Target DB')).toBeVisible();
    expect(screen.getByText(/Column length mismatch/)).toBeVisible();
    expect(screen.getByText('NULL')).toBeVisible();
    expect(screen.getByText('MASKED')).toBeVisible();

    // Proceed to Step 4
    fireEvent.click(screen.getByRole('button', { name: /Next: Execute & Audit/i }));
    expect(await screen.findByText('Dry-Run warning (Step 3)')).toBeVisible();

    // Start migration
    fireEvent.click(screen.getByRole('button', { name: /Start Migration/i }));
    await waitFor(() => expect(startSpy).toHaveBeenCalledTimes(1));
    expect(await screen.findByText(/Copying & masking CORE\.CUSTOMERS/)).toBeVisible();

    // Emit SSE COMPLETED event
    await act(async () => {
      MockEventSource.instances[0].emitStatus(completedRun);
    });
    expect(await screen.findByText('0 Leaks ✓')).toBeVisible();
    expect(screen.getByText('CORE.CUSTOMERS.EMAIL')).toBeVisible();

    // Inspect exported SQL file (truncated > 250 lines)
    fireEvent.click(screen.getByRole('button', { name: 'Inspect' }));
    const inspectDialog = await screen.findByRole('dialog');
    expect(within(inspectDialog).getByText('First 250 lines')).toBeVisible();
    fireEvent.click(within(inspectDialog).getByRole('button', { name: /Copy Preview/i }));

    // Rollback Target DB
    fireEvent.click(screen.getByRole('button', { name: /Rollback Target DB/i }));
    await waitFor(() => expect(rollbackSpy).toHaveBeenCalledWith('run-cm-1', expect.any(Object)));
    expect((await screen.findAllByText('Rolled Back')).length).toBeGreaterThanOrEqual(1);
    expect(onRunCreated).toHaveBeenCalled();
  });
});
