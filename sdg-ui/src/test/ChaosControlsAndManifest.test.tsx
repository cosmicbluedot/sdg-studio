import { MantineProvider } from '@mantine/core';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { useState } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api';
import { RunPanel } from '../components/RunPanel';
import { RunLauncherCard } from '../components/runs/RunLauncherCard';
import { RunQualityReport } from '../components/runs/RunQualityReport';
import type { ChaosConfig, ExportFormat, RunStatusResponse, TableDef } from '../types';

const TABLES: TableDef[] = [
  {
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
  },
];

describe('ChaosControlsBand, RunPanel forwarding, and ChaosManifestCard', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('shows JDBC warning in RunLauncherCard when chaos is enabled with JDBC and !allowConstraintViolations', () => {
    function LauncherHarness() {
      const [formats, setFormats] = useState<ExportFormat[]>(['SQL']);
      const [chaosConfig, setChaosConfig] = useState<ChaosConfig>({
        enabled: false,
        rate: 0.01,
        modes: [],
        targetTables: [],
        allowConstraintViolations: false,
      });
      return (
        <MantineProvider env="test">
          <RunLauncherCard
            workspace="shop"
            tables={TABLES}
            projectScope={{ hasScope: false, coreIds: new Set(), fkDepIds: new Set(), corePlusFkIds: new Set() }}
            canRun
            canEdit
            hasBlockingErrors={false}
            hasUnsavedChanges={false}
            validationIssues={[]}
            formats={formats}
            onFormatsChange={setFormats}
            generateBulkScripts={false}
            onGenerateBulkScriptsChange={vi.fn()}
            seedOverride={42}
            onSeedOverrideChange={vi.fn()}
            scopeMode="all"
            onScopeModeChange={vi.fn()}
            subsetTables={[]}
            onSubsetTablesChange={vi.fn()}
            includeChildTables={false}
            onIncludeChildTablesChange={vi.fn()}
            chaosConfig={chaosConfig}
            onChaosConfigChange={setChaosConfig}
            effectiveSources={[{ id: 'default', name: 'PG', dialect: 'POSTGRESQL', ddlFiles: [] }]}
            targets={{}}
            onUpdateTarget={vi.fn()}
            onApplyFirstCredentialsToAll={vi.fn()}
            testResults={{}}
            testingDs={null}
            onTestTarget={vi.fn()}
            launching={false}
            onStartRun={vi.fn()}
          />
        </MantineProvider>
      );
    }

    render(<LauncherHarness />);

    fireEvent.click(screen.getByRole('button', { name: /Opt-In Chaos Injection/i }));
    fireEvent.click(screen.getByRole('switch', { name: /Enable Chaos Fault Injection/i }));
    fireEvent.click(screen.getByLabelText('Bad Date Format'));

    expect(screen.queryByText(/JDBC Chaos Guard Active/i)).not.toBeInTheDocument();

    // Selecting Direct DB (JDBC) surfaces the JDBC Chaos Guard warning
    fireEvent.click(screen.getByText('Direct DB (JDBC)'));
    expect(screen.getByText(/JDBC Chaos Guard Active/i)).toBeVisible();

    // Enabling Allow JDBC constraint violations clears the warning
    fireEvent.click(screen.getByRole('switch', { name: /Allow JDBC constraint violations/i }));
    expect(screen.queryByText(/JDBC Chaos Guard Active/i)).not.toBeInTheDocument();
  });

  it('forwards chaosConfig from RunPanel to api.startGeneration when enabled', async () => {
    vi.spyOn(api, 'listWorkspaceRuns').mockResolvedValue([]);
    const startSpy = vi.spyOn(api, 'startGeneration').mockResolvedValue({
      runId: 'run-chaos-1',
      workspace: 'shop',
      status: 'COMPLETED',
      startedAt: '2026-01-01T00:00:00Z',
      finishedAt: '2026-01-01T00:00:01Z',
      formats: ['SQL'],
      currentTable: null,
      rowsEmitted: 50,
      exportedFiles: ['orders.sql'],
      hasManifest: false,
      qualityReport: null,
      error: null,
    });

    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false, gcTime: 0 } } });
    render(
      <QueryClientProvider client={queryClient}>
        <MantineProvider env="test">
          <RunPanel workspace="shop" defaultSeed={42} dataSources={[]} tables={TABLES} />
        </MantineProvider>
      </QueryClientProvider>
    );

    await screen.findByRole('button', { name: 'Run Generator' });
    fireEvent.click(screen.getByRole('button', { name: /Opt-In Chaos Injection/i }));
    fireEvent.click(screen.getByRole('switch', { name: /Enable Chaos Fault Injection/i }));
    fireEvent.change(screen.getByLabelText(/Injection Rate/i), { target: { value: '5' } });
    fireEvent.click(screen.getByLabelText('Bad Date Format'));

    fireEvent.click(screen.getByRole('button', { name: 'Run Generator' }));

    await waitFor(() => {
      expect(startSpy).toHaveBeenCalledTimes(1);
      expect(startSpy.mock.calls[0][1].chaosConfig).toEqual({
        enabled: true,
        rate: 0.05,
        modes: ['BAD_DATE_FORMAT'],
        targetTables: [],
        allowConstraintViolations: false,
        maxInjections: null,
      });
    });
  });

  it('renders ChaosManifestCard inside RunQualityReport when chaosManifest is present and omits it otherwise', () => {
    const baseRun: RunStatusResponse = {
      runId: 'run-manifest-1',
      workspace: 'shop',
      status: 'COMPLETED',
      startedAt: '2026-01-01T00:00:00Z',
      finishedAt: '2026-01-01T00:00:02Z',
      formats: ['SQL'],
      currentTable: null,
      rowsEmitted: 100,
      exportedFiles: ['orders.sql'],
      hasManifest: false,
      error: null,
      qualityReport: {
        projectName: 'shop',
        seed: 42,
        durationMs: 250,
        totalRowsGenerated: 100,
        rowsPerSecond: 400,
        allForeignKeysVerified: true,
        tables: [
          { table: 'CORE.ORDERS', mode: 'GENERATE', rowsGenerated: 100, deferredUpdates: 0, scenarioCounts: {} },
        ],
      },
    };

    const { rerender } = render(
      <MantineProvider env="test">
        <RunQualityReport run={baseRun} />
      </MantineProvider>
    );
    expect(screen.queryByText('Chaos Injection Manifest')).not.toBeInTheDocument();

    rerender(
      <MantineProvider env="test">
        <RunQualityReport
          run={{
            ...baseRun,
            chaosManifest: {
              enabled: true,
              configuredRate: 0.05,
              totalRowsObserved: 100,
              totalInjections: 3,
              countsByMode: { BAD_DATE_FORMAT: 2, NULL_NON_NULLABLE: 1 },
              countsByTable: { 'CORE.ORDERS': 3 },
              injections: [
                {
                  table: 'CORE.ORDERS',
                  rowIndex: 7,
                  column: 'ORDER_DATE',
                  mode: 'BAD_DATE_FORMAT',
                  originalValue: '2026-01-15',
                  injectedValue: '99/99/BAD',
                },
              ],
            },
          }}
        />
      </MantineProvider>
    );

    expect(screen.getByText('Chaos Injection Manifest')).toBeVisible();
    expect(screen.getByText('Rate: 5%')).toBeVisible();
    expect(screen.getByText('3 injections')).toBeVisible();
    expect(screen.getByText('BAD_DATE_FORMAT: 2')).toBeVisible();
    expect(screen.getByText('CORE.ORDERS: 3')).toBeVisible();
    expect(screen.getByText('ORDER_DATE')).toBeVisible();
    expect(screen.getByText('99/99/BAD')).toBeVisible();
  });
});
