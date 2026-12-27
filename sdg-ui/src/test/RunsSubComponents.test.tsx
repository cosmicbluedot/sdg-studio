import { MantineProvider } from '@mantine/core';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { useState } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { ErrorBoundary } from '../components/ErrorBoundary';
import {
  ArtifactPreviewModal,
  RunDownloadsPanel,
  RunHeaderActionButtons,
  RunRollbackPanel,
} from '../components/runs/RunArtifactsAndModals';
import { RunDetailInspectorCard } from '../components/runs/RunDetailInspectorCard';
import { RunStatusBadge } from '../components/runs/RunHistoryList';
import { RunLauncherCard } from '../components/runs/RunLauncherCard';
import { RunQualityReport } from '../components/runs/RunQualityReport';
import { ValidationIssuesBanner } from '../components/ValidationIssuesBanner';
import type {
  DataSourceConfig,
  ExportFormat,
  JdbcTargetSpec,
  RunStatusResponse,
  TableDef,
  ValidationIssue,
} from '../types';

const SOURCES: DataSourceConfig[] = [
  { id: 'pg', name: 'Core PG', dialect: 'POSTGRESQL', ddlFiles: [] },
  { id: 'my', name: 'Analytics MySQL', dialect: 'MYSQL', ddlFiles: [] },
];

const TABLES: TableDef[] = [
  {
    id: { dataSource: 'pg', schema: 'CORE', name: 'USERS' },
    columns: [],
    primaryKeyColumns: ['ID'],
    foreignKeys: [],
    checkConstraints: [],
  },
  {
    id: { dataSource: 'pg', schema: 'CORE', name: 'ORDERS' },
    columns: [],
    primaryKeyColumns: ['ID'],
    foreignKeys: [
      {
        name: 'FK1',
        sourceTable: { dataSource: 'pg', schema: 'CORE', name: 'ORDERS' },
        sourceColumns: ['USER_ID'],
        targetTable: { dataSource: 'pg', schema: 'CORE', name: 'USERS' },
        targetColumns: ['ID'],
        logical: false,
      },
    ],
    checkConstraints: [],
  },
  {
    id: { dataSource: 'pg', schema: 'CORE', name: 'ORDER_ITEMS' },
    columns: [],
    primaryKeyColumns: ['ID'],
    foreignKeys: [
      {
        name: 'FK2',
        sourceTable: { dataSource: 'pg', schema: 'CORE', name: 'ORDER_ITEMS' },
        sourceColumns: ['ORDER_ID'],
        targetTable: { dataSource: 'pg', schema: 'CORE', name: 'ORDERS' },
        targetColumns: ['ID'],
        logical: false,
      },
    ],
    checkConstraints: [],
  },
];

describe('RunLauncherCard, RunQualityReport, RunArtifactsAndModals, ValidationIssuesBanner, ErrorBoundary', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('exercises RunLauncherCard with multi-DS JDBC targets, subset slice preview, unsaved draft, and validation quick-fix', async () => {
    const onSaveDraft = vi.fn().mockResolvedValue(undefined);
    const onApplyFix = vi.fn().mockResolvedValue(undefined);
    const onApplyFirst = vi.fn();
    const onTestTarget = vi.fn();
    const onStartRun = vi.fn();

    const issues: ValidationIssue[] = [
      {
        severity: 'ERROR',
        code: 'CONFLICT_1',
        table: 'CORE.ORDERS',
        column: 'AMOUNT',
        ruleType: 'RANGE',
        message: 'Min exceeds max',
        precedenceNote: null,
        quickFix: { action: 'SWAP_BOUNDS', label: 'Fix Bounds', description: 'Swap min and max', params: {} },
      },
      {
        severity: 'WARNING',
        code: 'PREC_1',
        table: 'CORE.ORDERS',
        column: 'STATUS',
        ruleType: 'LIFECYCLE',
        message: 'Lifecycle overrides column rule',
        precedenceNote: 'Lifecycle step overrides take precedence over AUTO',
        quickFix: { action: 'CLEAR_COL', label: 'Clear Rule', description: 'Clear redundant rule', params: {} },
      },
    ];

    function Harness() {
      const [formats, setFormats] = useState<ExportFormat[]>(['CSV', 'JDBC']);
      const [scopeMode, setScopeMode] = useState<'project' | 'all' | 'subset'>('subset');
      const [subsetTables, setSubsetTables] = useState<string[]>(['pg::CORE.ORDERS']);
      const [includeChildren, setIncludeChildren] = useState(true);
      const [targets, setTargets] = useState<Record<string, JdbcTargetSpec>>({
        pg: {
          jdbcUrl: 'jdbc:postgresql://pg:5432/db',
          username: 'u',
          password: 'p',
          loadMode: 'APPEND',
          allowProdOverride: false,
        },
        my: {
          jdbcUrl: 'jdbc:mysql://my:3306/db',
          username: 'u',
          password: 'p',
          loadMode: 'APPEND',
          allowProdOverride: false,
        },
      });
      return (
        <MantineProvider env="test">
          <RunLauncherCard
            workspace="shop"
            tables={TABLES}
            projectScope={{
              hasScope: true,
              coreIds: new Set(['pg::CORE.ORDERS']),
              fkDepIds: new Set(['pg::CORE.USERS']),
              corePlusFkIds: new Set(['pg::CORE.ORDERS', 'pg::CORE.USERS']),
            }}
            canRun
            canEdit
            hasBlockingErrors={false}
            hasUnsavedChanges
            onSaveDraft={onSaveDraft}
            validationIssues={issues}
            onApplyFix={onApplyFix}
            formats={formats}
            onFormatsChange={setFormats}
            generateBulkScripts={false}
            onGenerateBulkScriptsChange={vi.fn()}
            seedOverride={42}
            onSeedOverrideChange={vi.fn()}
            scopeMode={scopeMode}
            onScopeModeChange={setScopeMode}
            subsetTables={subsetTables}
            onSubsetTablesChange={setSubsetTables}
            includeChildTables={includeChildren}
            onIncludeChildTablesChange={setIncludeChildren}
            effectiveSources={SOURCES}
            targets={targets}
            onUpdateTarget={(id, p) => setTargets((prev) => ({ ...prev, [id]: { ...prev[id], ...p } }))}
            onApplyFirstCredentialsToAll={onApplyFirst}
            testResults={{ pg: { ok: true, msg: 'PG OK' }, my: { ok: false, msg: 'MySQL err' } }}
            testingDs={null}
            onTestTarget={onTestTarget}
            launching={false}
            onStartRun={onStartRun}
          />
        </MantineProvider>
      );
    }

    render(<Harness />);

    // Subset preview badges (selected ORDERS + parent USERS + child ORDER_ITEMS = 3 total)
    expect(screen.getByText('3 total tables will run')).toBeVisible();
    expect(screen.getByText('+1 auto-included parent')).toBeVisible();
    expect(screen.getByText('+1 auto-included child')).toBeVisible();

    // Atomic Save & Run CTA when unsaved changes exist (enabled when no blocking errors)
    expect(screen.getByRole('button', { name: 'Save & Run' })).toBeEnabled();

    // JDBC target actions
    expect(screen.getByText('PG OK')).toBeVisible();
    expect(screen.getByText('MySQL err')).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: /Copy credentials from Core PG to all/i }));
    expect(onApplyFirst).toHaveBeenCalledTimes(1);
    fireEvent.click(screen.getAllByRole('button', { name: 'Test Connection' })[0]);
    expect(onTestTarget).toHaveBeenCalledWith(SOURCES[0]);
    fireEvent.click(screen.getByLabelText(/Allow MySQL LOCAL INFILE/i));
    expect(screen.queryByRole('button', { name: /Live Preview|Preview Graph/i })).not.toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: 'Save & Run' }));
    await waitFor(() => {
      expect(onSaveDraft).toHaveBeenCalledTimes(1);
      expect(onStartRun).toHaveBeenCalledTimes(1);
    });
  });

  it('renders RunQualityReport across full Statistical Fidelity, CopyMaskAudit, and pending state', () => {
    const fullRun: RunStatusResponse = {
      runId: 'run-full-1',
      workspace: 'shop',
      status: 'COMPLETED',
      startedAt: '2026-01-01T00:00:00Z',
      finishedAt: '2026-01-01T00:00:02Z',
      formats: ['SQL'],
      currentTable: null,
      rowsEmitted: 500,
      exportedFiles: ['orders.sql'],
      hasManifest: true,
      error: null,
      postLoadCounts: { 'CORE.ORDERS': 400, 'CORE.REF': 100 },
      qualityReport: {
        projectName: 'shop',
        seed: 42,
        totalRowsGenerated: 500,
        durationMs: 1200,
        rowsPerSecond: 416,
        allForeignKeysVerified: true,
        allAssertionsPassed: false,
        assertions: [
          { name: 'Min orders', table: 'CORE.ORDERS', passed: true, details: '400 >= 100' },
          { name: 'Zero nulls', table: 'CORE.ORDERS', passed: false, details: '2% > 0%' },
        ],
        statisticalFidelity: {
          overallScorePct: 92.4,
          columnCurves: [
            {
              table: 'CORE.ORDERS',
              column: 'AMT',
              distribution: 'LOG_NORMAL',
              targetMedian: 50,
              observedMedian: 51,
              targetP10: 14,
              observedP10: 15,
              targetP90: 175,
              observedP90: 180,
              ksDistance: 0.03,
              sampleCount: 400,
              fidelityScorePct: 95.1,
              status: 'PASS',
            },
            {
              table: 'CORE.ORDERS',
              column: 'DISC',
              distribution: 'NORMAL',
              targetMedian: 10,
              observedMedian: 12,
              targetP10: 4,
              observedP10: 5,
              targetP90: 18,
              observedP90: 20,
              ksDistance: 0.12,
              sampleCount: 8,
              fidelityScorePct: 0,
              status: 'LOW_SAMPLE',
            },
          ],
          correlations: [
            {
              table: 'CORE.ORDERS',
              ruleName: 'AMT vs QTY',
              columnA: 'AMT',
              columnB: 'QTY',
              targetR: 0.8,
              observedR: 0.78,
              pairCount: 400,
              fidelityScorePct: 97.5,
              status: 'PASS',
              tailDegreesOfFreedom: 4,
              observedJointTailPct: 6.5,
            },
          ],
          categoricals: [
            {
              table: 'CORE.ORDERS',
              column: 'STATUS',
              topExpected: 'OPEN (60%)',
              topObserved: 'OPEN (59%)',
              totalVariationDistance: 0.015,
              sampleCount: 400,
              fidelityScorePct: 98.5,
              status: 'PASS',
            },
          ],
          seasonals: [
            {
              table: 'CORE.ORDERS',
              column: 'CREATED_AT',
              distribution: 'BUSINESS_HOURS',
              totalVariationDistance: 0.04,
              sampleCount: 400,
              fidelityScorePct: 96.0,
              status: 'PASS',
            },
          ],
          rules: [
            {
              table: 'CORE.ORDERS',
              ruleType: 'LIFECYCLE',
              ruleName: 'Order steps',
              targetSummary: '3 steps',
              observedSummary: '3 steps',
              sampleCount: 400,
              fidelityScorePct: 99,
              status: 'PASS',
            },
            {
              table: 'CORE.ORDERS',
              ruleType: 'XOR_SPLIT',
              ruleName: 'Pay XOR',
              targetSummary: '1 of 2',
              observedSummary: '1 of 2',
              sampleCount: 5,
              fidelityScorePct: null,
              status: 'LOW_SAMPLE',
            },
            {
              table: 'CORE.ORDERS',
              ruleType: 'CUSTOM',
              ruleName: 'Info rule',
              targetSummary: 'info',
              observedSummary: 'ok',
              sampleCount: 10,
              fidelityScorePct: null,
              status: 'INFO',
            },
          ],
          diagnostics: ['Small sample on DISC'],
        },
        tables: [
          {
            table: 'CORE.ORDERS',
            mode: 'GENERATE',
            rowsGenerated: 400,
            deferredUpdates: 0,
            scenarioCounts: { vip: 40 },
          },
          { table: 'CORE.REF', mode: 'SEED_FILE', rowsGenerated: 100, deferredUpdates: 0, scenarioCounts: {} },
          { table: 'CORE.AUDIT', mode: 'SKIP', rowsGenerated: 0, deferredUpdates: 0, scenarioCounts: {} },
          { table: 'CORE.LOOKUP', mode: 'EXISTING_DB', rowsGenerated: 0, deferredUpdates: 0, scenarioCounts: {} },
        ],
      },
    };

    const { rerender } = render(
      <MantineProvider env="test">
        <RunQualityReport run={fullRun} />
      </MantineProvider>
    );

    expect(screen.getByText('92.4% Match')).toBeVisible();
    expect(screen.getByText('Student-t df=4')).toBeVisible();
    expect(screen.getByText('vip: 40')).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: /Statistical Diagnostics \(1\)/i }));
    expect(screen.getByText(/Small sample on DISC/)).toBeInTheDocument();

    // CopyMaskAudit report view
    rerender(
      <MantineProvider env="test">
        <RunQualityReport
          run={{
            runId: 'run-cm-2',
            workspace: 'shop',
            status: 'COMPLETED',
            startedAt: '2026-01-01T00:00:00Z',
            finishedAt: '2026-01-01T00:00:40Z',
            formats: ['SQL'],
            currentTable: null,
            rowsEmitted: 20,
            exportedFiles: [],
            hasManifest: false,
            qualityReport: null,
            error: null,
            postLoadCounts: { 'CORE.USERS': 20 },
            copyMaskAudit: {
              totalRowsCopied: 20,
              totalValuesMasked: 20,
              rowsPerSecond: 500,
              durationMs: 40,
              parallelismUsed: 2,
              piiLeakChecksFailed: 0,
              fkMode: 'FK_COHERENT',
              rowsByTable: { 'CORE.USERS': 20 },
              maskedColumns: ['CORE.USERS.EMAIL'],
              warnings: [],
            },
          }}
        />
      </MantineProvider>
    );
    expect(screen.getByText('CORE.USERS.EMAIL')).toBeVisible();

    // Pending state
    rerender(
      <MantineProvider env="test">
        <RunQualityReport
          run={{
            runId: 'run-pend',
            workspace: 'shop',
            status: 'RUNNING',
            startedAt: '2026-01-01T00:00:00Z',
            finishedAt: null,
            formats: ['SQL'],
            currentTable: 'CORE.USERS',
            rowsEmitted: 0,
            exportedFiles: [],
            hasManifest: false,
            qualityReport: null,
            error: null,
          }}
        />
      </MantineProvider>
    );
    expect(screen.getByText(/Quality report will appear once generation completes/i)).toBeVisible();
  });

  it('exercises RunArtifactsAndModals, ValidationIssuesBanner reload, and ErrorBoundary recovery', () => {
    const onInspect = vi.fn();
    const onWorkbench = vi.fn();
    const onRollback = vi.fn();
    const onReloadDdls = vi.fn();

    const run: RunStatusResponse = {
      runId: 'run-art-1',
      workspace: 'shop',
      status: 'COMPLETED',
      startedAt: '2026-01-01T00:00:00Z',
      finishedAt: '2026-01-01T00:00:10Z',
      formats: ['SQL', 'PARQUET'],
      currentTable: null,
      rowsEmitted: 10,
      exportedFiles: ['orders.sql', 'orders.parquet'],
      fileDetails: [
        { path: 'orders.parquet', category: 'PARQUET', sizeBytes: 4096 },
        { path: 'orders.sql', category: 'SQL', sizeBytes: 1200 },
      ],
      hasManifest: true,
      manifestDataSources: ['pg', 'my'],
      qualityReport: null,
      error: null,
    };

    render(
      <MantineProvider env="test">
        <RunHeaderActionButtons run={run} />
        <RunDownloadsPanel
          run={run}
          previewLoadingPath={null}
          onInspectArtifact={onInspect}
          onOpenSqlWorkbench={onWorkbench}
        />
        <RunRollbackPanel run={run} rollingBack={false} onRollback={onRollback} />
        <ArtifactPreviewModal
          previewFile={{ path: 'orders.sql', content: 'INSERT INTO t VALUES (1);', truncated: true }}
          onClose={vi.fn()}
        />
        <ValidationIssuesBanner
          issues={[
            {
              severity: 'ERROR',
              code: 'E1',
              table: null,
              column: null,
              ruleType: 'DDL',
              message: 'Broken DDL',
              precedenceNote: null,
              quickFix: null,
            },
          ]}
          onReloadDdls={onReloadDdls}
        />
      </MantineProvider>
    );

    const inspectButtons = screen.getAllByRole('button', { name: 'Inspect' });
    expect(inspectButtons).toHaveLength(2);
    fireEvent.click(inspectButtons[0]);
    expect(onInspect).toHaveBeenCalledWith('run-art-1', 'orders.sql');
    fireEvent.click(inspectButtons[1]);
    expect(onInspect).toHaveBeenCalledWith('run-art-1', 'orders.parquet');
    const wbButtons = screen.getAllByRole('button', { name: 'Query in SQL Workbench' });
    expect(wbButtons).toHaveLength(1);
    fireEvent.click(wbButtons[0]);
    expect(onWorkbench).toHaveBeenCalledWith('run-art-1', 'orders.parquet');
    fireEvent.click(screen.getByRole('button', { name: 'Rollback All Databases' }));
    expect(onRollback).toHaveBeenCalledWith(run);
    fireEvent.click(screen.getByRole('button', { name: 'Reload from DDLs' }));
    expect(onReloadDdls).toHaveBeenCalledTimes(1);

    // ErrorBoundary catches render error and recovers on Reset
    vi.spyOn(console, 'error').mockImplementation(() => {});
    let shouldThrow = true;
    function FlakyChild() {
      if (shouldThrow) throw new Error('Boom!');
      return <div>Recovered safely</div>;
    }
    const onReset = vi.fn(() => {
      shouldThrow = false;
    });
    render(
      <MantineProvider env="test">
        <ErrorBoundary scopeLabel="RunPanel" onReset={onReset}>
          <FlakyChild />
        </ErrorBoundary>
      </MantineProvider>
    );
    expect(screen.getByText(/Something went wrong in this view/i)).toBeVisible();
    expect(screen.getByText('Boom!')).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: 'Recover View' }));
    expect(onReset).toHaveBeenCalledTimes(1);
    expect(screen.getByText('Recovered safely')).toBeVisible();
  });

  it('renders accurate status badges for CANCELLED and PENDING runs and red Failed FK integrity', () => {
    const failedFkRun: RunStatusResponse = {
      runId: 'run-fk-fail',
      workspace: 'shop',
      status: 'COMPLETED',
      formats: ['SQL'],
      currentTable: null,
      rowsEmitted: 20,
      startedAt: '2026-01-01T00:00:00Z',
      finishedAt: '2026-01-01T00:00:02Z',
      error: null,
      exportedFiles: [],
      hasManifest: false,
      qualityReport: {
        projectName: 'shop',
        seed: 7,
        totalRowsGenerated: 20,
        durationMs: 250,
        rowsPerSecond: 80,
        allForeignKeysVerified: false,
        allAssertionsPassed: true,
        assertions: [],
        tables: [],
      },
    };
    render(
      <MantineProvider env="test">
        <RunStatusBadge status="CANCELLED" />
        <RunStatusBadge status="PENDING" />
        <RunQualityReport run={failedFkRun} />
      </MantineProvider>
    );
    expect(screen.getByText('Cancelled')).toBeVisible();
    expect(screen.getByText('Queued')).toBeVisible();
    expect(screen.getByText('Failed')).toBeVisible();
  });

  it('renders RunDetailInspectorCard determinate progress, 120x24 sparkline canvas, and semantic Copy ID button', () => {
    const runningRun: RunStatusResponse = {
      runId: 'run-det-1',
      workspace: 'shop',
      status: 'RUNNING',
      formats: ['SQL'],
      currentTable: 'CORE.ORDERS',
      rowsEmitted: 2500,
      estimatedTargetRows: 10000,
      completedTables: 2,
      totalTables: 5,
      startedAt: '2026-01-01T00:00:00Z',
      finishedAt: null,
      exportedFiles: [],
      hasManifest: false,
      qualityReport: null,
      error: null,
    };

    render(
      <MantineProvider env="test">
        <RunDetailInspectorCard
          selectedRun={runningRun}
          runNumber={4}
          canRun
          previewLoadingPath={null}
          rollingBack={false}
          throughputSamples={[1200, 1850, 2400]}
          onCancelRun={vi.fn()}
          onInspectArtifact={vi.fn()}
          onRollback={vi.fn()}
        />
      </MantineProvider>
    );

    expect(screen.getByRole('button', { name: 'run-det-1' })).toBeVisible();
    expect(screen.getByText('Table 2 of 5')).toBeVisible();
    expect(screen.getByText('2,500 / 10,000 rows (25%)')).toBeVisible();
    expect(screen.getByText('2,400 rows/s')).toBeVisible();
    const sparkline = screen.getByLabelText(/Live throughput sparkline/i);
    expect(sparkline.tagName).toBe('CANVAS');
    expect(sparkline).toHaveAttribute('width', '120');
    expect(sparkline).toHaveAttribute('height', '24');
    expect(screen.getByRole('progressbar')).toHaveAttribute('aria-valuenow', '25');
  });

  it('virtualizes RunQualityReport tables and CopyMaskAudit tables when rows exceed 60', () => {
    const manyTables = Array.from({ length: 85 }, (_, i) => ({
      table: `CORE.T_${String(i).padStart(3, '0')}`,
      mode: 'GENERATE' as const,
      rowsGenerated: 100,
      deferredUpdates: 0,
      scenarioCounts: {},
    }));
    const manyAuditRows = Object.fromEntries(
      Array.from({ length: 85 }, (_, i) => [`CORE.M_${String(i).padStart(3, '0')}`, 50])
    );

    const { rerender } = render(
      <MantineProvider env="test">
        <RunQualityReport
          run={{
            runId: 'run-virt-1',
            workspace: 'shop',
            status: 'COMPLETED',
            startedAt: '2026-01-01T00:00:00Z',
            finishedAt: '2026-01-01T00:00:05Z',
            formats: ['SQL'],
            currentTable: null,
            rowsEmitted: 8500,
            exportedFiles: [],
            hasManifest: false,
            error: null,
            qualityReport: {
              projectName: 'shop',
              seed: 1,
              durationMs: 500,
              totalRowsGenerated: 8500,
              rowsPerSecond: 17000,
              allForeignKeysVerified: true,
              tables: manyTables,
            },
          }}
        />
      </MantineProvider>
    );

    expect(screen.getByText('CORE.T_000')).toBeVisible();
    expect(screen.queryByText('CORE.T_084')).not.toBeInTheDocument();

    rerender(
      <MantineProvider env="test">
        <RunQualityReport
          run={{
            runId: 'run-virt-2',
            workspace: 'shop',
            status: 'COMPLETED',
            startedAt: '2026-01-01T00:00:00Z',
            finishedAt: '2026-01-01T00:00:05Z',
            formats: ['SQL'],
            currentTable: null,
            rowsEmitted: 4250,
            exportedFiles: [],
            hasManifest: false,
            error: null,
            qualityReport: null,
            copyMaskAudit: {
              totalRowsCopied: 4250,
              totalValuesMasked: 425,
              piiLeakChecksFailed: 0,
              fkMode: 'FK_COHERENT',
              rowsByTable: manyAuditRows,
              maskedColumns: [],
              warnings: [],
            },
          }}
        />
      </MantineProvider>
    );

    expect(screen.getByText('CORE.M_000')).toBeVisible();
    expect(screen.queryByText('CORE.M_084')).not.toBeInTheDocument();
  });
});
