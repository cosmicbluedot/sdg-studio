import { MantineProvider } from '@mantine/core';
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { useState } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api';
import { CopyMaskView } from '../components/CopyMaskView';
import { CopyMaskPreFlightBar } from '../components/copyMask/CopyMaskPreFlightBar';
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

  it('configures Connections & Scope, sparse table overrides drawer, Engine/Safety disclosure band, and persistent danger banner', async () => {
    const testDbSpy = vi
      .spyOn(api, 'testDb')
      .mockResolvedValueOnce({ connected: true, productName: 'PostgreSQL', productVersion: '16.2' })
      .mockRejectedValueOnce(new Error('Refused'));

    render(<Harness />);

    // Connections & Scope tab is active by default alongside full-width Pre-Flight & Launch bar
    expect(screen.getByRole('tab', { name: /Connections & Scope/i })).toHaveAttribute('aria-selected', 'true');
    expect(screen.getByRole('region', { name: /Migration pre-flight and launch/i })).toBeVisible();

    // Open Target Configure Drawer (Option A 2-row strip + 480px StudioDrawer)
    fireEvent.click(screen.getByRole('button', { name: /Configure Target Destination/i }));
    const targetDrawer = await screen.findByRole('dialog');
    fireEvent.change(within(targetDrawer).getByLabelText('Target Dev/QA JDBC URL'), {
      target: { value: 'jdbc:mysql://qa:3306/app' },
    });

    // Toggle CSV format chip inside Target drawer and close
    fireEvent.click(within(targetDrawer).getByText('CSV'));
    fireEvent.click(within(targetDrawer).getByRole('button', { name: 'Done' }));
    expect(screen.getByText(/jdbc:mysql:\/\/qa:3306\/app/)).toBeVisible();

    // Expand Engine, Crypto & Safety Overrides disclosure band
    fireEvent.click(screen.getByRole('button', { name: /Engine, Crypto & Safety Overrides/i }));
    expect(screen.getByLabelText(/Allow MySQL LOCAL INFILE/i)).toBeVisible();
    fireEvent.click(screen.getByLabelText(/Allow MySQL LOCAL INFILE/i));
    fireEvent.click(screen.getByLabelText('Allow protected prod host'));
    fireEvent.click(screen.getByLabelText('Allow same Source & Target DB'));
    fireEvent.click(screen.getByLabelText(/Include offline native bulk loader scripts/i));

    // Persistent danger banner appears whenever safety overrides are armed
    expect(screen.getByText(/Destructive Write or Safety Guard Override Armed/i)).toBeVisible();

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

    // Toggle All rows switch and add a sparse Table Override via narrow StudioDrawer
    fireEvent.click(screen.getByLabelText('All rows'));
    fireEvent.click(screen.getByRole('button', { name: /Add Table Override/i }));
    const overrideDrawer = await screen.findByRole('dialog');
    fireEvent.click(within(overrideDrawer).getByRole('textbox', { name: 'Table' }));
    fireEvent.click(screen.getByRole('option', { name: 'pg::CORE.ORDERS' }));
    fireEvent.change(within(overrideDrawer).getByLabelText(/Read-Only SQL WHERE Filter/i), {
      target: { value: "STATUS = 'OPEN'" },
    });
    fireEvent.click(within(overrideDrawer).getByRole('button', { name: /Save Override/i }));
    expect(await screen.findByText(/WHERE STATUS = 'OPEN'/)).toBeVisible();
  });

  it('configures PII Policy tab, auto-detect review drawer, FPE options, sandbox drawer, save, revert, and clear', async () => {
    const scanSpy = vi.spyOn(api, 'scanPii').mockResolvedValue({
      findings: [
        {
          table: 'pg::CORE.CUSTOMERS',
          column: 'CARD_NUM',
          category: 'CREDIT_CARD',
          sensitivity: 'HIGH',
          confidence: 0.96,
          source: 'NAME',
          strategy: 'FPE_CREDIT_CARD',
          suggestedGeneratorType: 'FAKER',
          suggestedProvider: 'finance.creditCard',
          reason: 'Matched credit card column name',
        },
      ],
    });
    const applySpy = vi.spyOn(api, 'applyPii').mockImplementation(async (_ws, req) => {
      const base = req.config ?? BASE_CONFIG;
      return {
        config: {
          ...base,
          masking: {
            ...base.masking,
            tables: {
              ...(base.masking?.tables ?? {}),
              'pg::CORE.CUSTOMERS': {
                ...(base.masking?.tables?.['pg::CORE.CUSTOMERS'] ?? {}),
                CARD_NUM: 'FPE_CREDIT_CARD',
              },
            },
          },
        },
        issues: [],
        details: [],
        generationRulesAdded: 0,
        maskingRulesAdded: 1,
      };
    });
    const onSave = vi.fn().mockResolvedValue(undefined);
    const onRevert = vi.fn();

    render(<Harness onSaveConfig={onSave} onRevertConfig={onRevert} />);

    // Switch to PII Policy underline tab
    fireEvent.click(screen.getByRole('tab', { name: /PII Policy/i }));
    expect(await screen.findByText('Per-Table PII Masking Policy')).toBeVisible();

    // Auto-detect PII opens Review & Apply drawer instead of silently mutating draft
    fireEvent.click(screen.getByRole('button', { name: /Auto-Detect PII Columns/i }));
    const piiDrawer = await screen.findByRole('dialog');
    await waitFor(() => expect(scanSpy).toHaveBeenCalledWith('billing', expect.any(AbortSignal)));
    expect(await within(piiDrawer).findByText('CARD_NUM')).toBeVisible();
    fireEvent.click(within(piiDrawer).getByRole('button', { name: /Apply Selected \(1\)/i }));
    await waitFor(() => expect(applySpy).toHaveBeenCalledTimes(1));

    // Select CUSTOMERS table and configure FPE options popover
    fireEvent.click(screen.getAllByText('CORE.CUSTOMERS')[0]);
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

  it('runs Dry-Run Preview Drawer, launches migration from docked rail, streams SSE completion, inspects artifact drawer, and confirms rollback', async () => {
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

    // Enter target URL via Target Configure Drawer so launch isn't blocked
    fireEvent.click(screen.getByRole('button', { name: /Configure Target Destination/i }));
    const targetDrawer = await screen.findByRole('dialog');
    fireEvent.change(within(targetDrawer).getByLabelText('Target Dev/QA JDBC URL'), {
      target: { value: 'jdbc:postgresql://qa:5432/app' },
    });
    fireEvent.click(within(targetDrawer).getByRole('button', { name: 'Done' }));

    // Trigger Dry-Run Preview Drawer directly from full-width Pre-Flight & Launch bar
    const bar = screen.getByRole('region', { name: /Migration pre-flight and launch/i });
    fireEvent.click(within(bar).getByRole('button', { name: /^Dry-Run Preview$/i }));
    await waitFor(() => expect(previewSpy).toHaveBeenCalledTimes(1));

    const dryRunDialog = await screen.findByRole('dialog');
    expect(within(dryRunDialog).getByText('Review Possible PII Echo')).toBeVisible();
    expect(within(dryRunDialog).getByText('Missing on Target DB')).toBeVisible();
    expect(within(dryRunDialog).getByText(/Column length mismatch/)).toBeVisible();
    expect(within(dryRunDialog).getByText('NULL')).toBeVisible();
    expect(within(dryRunDialog).getByText('MASKED')).toBeVisible();
    fireEvent.click(within(dryRunDialog).getByRole('button', { name: 'Done' }));

    // Bar shows Warnings pill and always-reachable Start Migration button
    expect(within(bar).getByText('Warnings')).toBeVisible();
    fireEvent.click(within(bar).getByRole('button', { name: /Start Migration/i }));
    await waitFor(() => expect(startSpy).toHaveBeenCalledTimes(1));
    expect((await screen.findAllByText(/Copying & masking CORE\.CUSTOMERS/)).length).toBeGreaterThanOrEqual(1);

    // Emit SSE COMPLETED event
    await act(async () => {
      MockEventSource.instances[0].emitStatus(completedRun);
    });
    expect(await screen.findByText('0 Leaks ✓')).toBeVisible();
    expect(screen.getByText('CORE.CUSTOMERS.EMAIL')).toBeVisible();

    // Inspect exported SQL file in wide StudioDrawer
    fireEvent.click(screen.getByRole('button', { name: 'Inspect' }));
    const inspectDialog = await screen.findByRole('dialog');
    expect(within(inspectDialog).getByText('First 250 lines')).toBeVisible();
    fireEvent.click(within(inspectDialog).getByRole('button', { name: /Copy Preview/i }));
    fireEvent.click(within(inspectDialog).getByRole('button', { name: 'Close drawer' }));

    // Rollback Target DB requires explicit StudioConfirmModal confirmation
    const activeStrip = screen.getByRole('region', { name: /Active migration run status/i });
    fireEvent.click(within(activeStrip).getByRole('button', { name: /Rollback Target DB/i }));
    const confirmDialog = await screen.findByRole('dialog');
    expect(within(confirmDialog).getByText('Confirm Target DB Rollback')).toBeVisible();
    fireEvent.click(within(confirmDialog).getByRole('button', { name: 'Rollback Target DB' }));
    await waitFor(() => expect(rollbackSpy).toHaveBeenCalledWith('run-cm-1', expect.any(Object)));
    expect((await screen.findAllByText('Rolled Back')).length).toBeGreaterThanOrEqual(1);
    expect(onRunCreated).toHaveBeenCalled();
  });

  it('disables launch and shows blocker alert in CopyMaskPreFlightBar when unmaskedBlockers > 0', () => {
    render(
      <MantineProvider env="test">
        <CopyMaskPreFlightBar
          sourceUrl="jdbc:postgresql://src:5432/app"
          targetUrl="jdbc:postgresql://dst:5432/dev"
          needsTargetJdbc
          targetLoadMode="APPEND"
          scopedTableCount={2}
          maskedColumnCount={0}
          policyReport={{
            detectedPiiColumns: 3,
            maskedColumns: 0,
            exemptedColumns: 0,
            unmaskedBlockers: 3,
            fkDriftWarnings: 0,
            totalTablesEvaluated: 2,
            passed: false,
            passedStrict: false,
            findings: [],
          }}
          previewData={null}
          previewLoading={false}
          isDirty={false}
          canEditPolicy
          canRun
          launching={false}
          activeRun={null}
          cliSnippet="sdg-cli copy-mask"
          onJumpToTab={vi.fn()}
          onOpenDryRun={vi.fn()}
          onRequestStartMigration={vi.fn()}
        />
      </MantineProvider>
    );
    expect(screen.getByRole('button', { name: /Start Migration/i })).toBeDisabled();
    expect(screen.getByText(/Mask or exempt 3 detected PII columns to unlock launch/i)).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: /3 unmasked/i }));
    fireEvent.click(screen.getByRole('button', { name: /Source: Ready/i }));
    fireEvent.click(screen.getByRole('button', { name: /Target: Append/i }));
    fireEvent.click(screen.getByRole('button', { name: /Not run/i }));
  });

  it('exercises Pre-Flight Bar CLI and Recent runs popovers plus readiness pills', async () => {
    const onJumpToTab = vi.fn();
    const onConfigureConnection = vi.fn();
    const onSelectRecentRun = vi.fn();
    const onOpenDryRun = vi.fn();
    const onRequestStartMigration = vi.fn();

    render(
      <MantineProvider env="test">
        <CopyMaskPreFlightBar
          sourceUrl="jdbc:postgresql://src:5432/app"
          targetUrl=""
          needsTargetJdbc={false}
          targetLoadMode="APPEND"
          scopedTableCount={4}
          maskedColumnCount={2}
          policyReport={null}
          previewData={{
            zeroPiiLeakVerified: true,
            fkMode: 'FK_COHERENT',
            targetChecked: false,
            plannedFkStatements: [],
            tables: [],
          }}
          previewLoading={false}
          isDirty
          canEditPolicy
          canRun
          launching={false}
          activeRun={null}
          recentRuns={[
            {
              runId: 'run-recent-123456',
              workspace: 'ws',
              status: 'COMPLETED',
              startedAt: '2026-01-01T00:00:00Z',
              finishedAt: '2026-01-01T00:00:10Z',
              formats: ['SQL'],
              currentTable: null,
              rowsEmitted: 1200,
              exportedFiles: [],
              hasManifest: false,
              qualityReport: null,
              error: null,
            },
          ]}
          cliSnippet="java -jar sdg-cli.jar copy-mask -p ws/sdg-project.yaml"
          onJumpToTab={onJumpToTab}
          onConfigureConnection={onConfigureConnection}
          onSelectRecentRun={onSelectRecentRun}
          onOpenDryRun={onOpenDryRun}
          onRequestStartMigration={onRequestStartMigration}
        />
      </MantineProvider>
    );

    expect(screen.getByRole('button', { name: /Target: Files only/i })).toBeVisible();
    expect(screen.getByRole('button', { name: /0 Leaks/i })).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: /Source: Ready/i }));
    expect(onConfigureConnection).toHaveBeenCalledWith('source');

    fireEvent.click(screen.getByRole('button', { name: /Recent \(1\)/i }));
    fireEvent.click(await screen.findByRole('button', { name: 'View Audit' }));
    expect(onSelectRecentRun).toHaveBeenCalledTimes(1);

    fireEvent.click(screen.getByRole('button', { name: /^CLI$/i }));
    expect(await screen.findByText('CI / CLI Command')).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: /Save & Run Migration/i }));
    expect(onRequestStartMigration).toHaveBeenCalledTimes(1);
  });
});
