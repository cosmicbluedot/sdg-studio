import { MantineProvider } from '@mantine/core';
import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api';
import { ZeroPiiProfilerModal } from '../components/modals/ZeroPiiProfilerModal';
import type { DataSourceConfig, ProfileResponse, ProjectConfig, TableDef } from '../types';

const DATA_SOURCES: DataSourceConfig[] = [
  { id: 'primary', name: 'Primary PG', dialect: 'POSTGRESQL', ddlFiles: ['schema.sql'] },
  { id: 'analytics', name: 'Analytics DB', dialect: 'MYSQL', ddlFiles: ['analytics.sql'] },
];

const TABLES: TableDef[] = [
  {
    id: { dataSource: null, schema: 'PUBLIC', name: 'ORDERS' },
    columns: [],
    primaryKeyColumns: ['ORDER_ID'],
    foreignKeys: [],
    checkConstraints: [],
  },
];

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

const SAMPLE_PROFILE_RESPONSE: ProfileResponse = {
  saved: false,
  profile: {
    schemaVersion: 1,
    generatedAt: '2026-03-01T00:00:00Z',
    sourceKind: 'IMPORTED_JSON',
    dialect: 'POSTGRESQL',
    privacy: {
      differentialPrivacyEnabled: true,
      epsilon: 2.0,
      kAnonymityThreshold: 5,
      maxEnumCardinality: 25,
      maxSampleRowsPerTable: 5000,
      suppressPiiHistograms: true,
      seed: 42,
    },
    tables: [
      {
        table: 'PUBLIC.ORDERS',
        rowCount: 12000,
        profiledRows: 5000,
        columns: [
          {
            column: 'TOTAL_AMOUNT',
            logicalType: 'DECIMAL',
            nonNullCount: 5000,
            nullRate: 0.02,
            distinctCount: 950,
            quantiles: [{ p: 0.5, value: 88.5 }],
            recommendedDistribution: 'LOGNORMAL',
            fitScorePct: 94.2,
            histogramSuppressed: false,
          },
          {
            column: 'STATUS',
            logicalType: 'VARCHAR',
            nonNullCount: 5000,
            nullRate: 0,
            distinctCount: 3,
            categoryCounts: { PAID: 3500, PENDING: 1000, CANCELLED: 500 },
            histogramSuppressed: false,
          },
          {
            column: 'CUSTOMER_EMAIL',
            logicalType: 'VARCHAR',
            nonNullCount: 5000,
            nullRate: 0,
            distinctCount: 4990,
            detectedPiiStrategy: 'EMAIL',
            histogramSuppressed: true,
          },
        ],
        correlations: [{ columnA: 'SUBTOTAL', columnB: 'TOTAL_AMOUNT', r: 0.92, pairCount: 5000, crossTable: false }],
        nullGroups: [],
        cardinalities: [],
        categoricalDeps: [],
        timeSeries: [],
      },
    ],
    piiFindings: [
      {
        table: 'PUBLIC.ORDERS',
        column: 'CUSTOMER_EMAIL',
        strategy: 'EMAIL',
        category: 'CONTACT',
        sensitivity: 'HIGH',
        confidence: 0.98,
        source: 'NAME_AND_CONTENT',
        reason: 'Matches email pattern',
      },
    ],
    notes: ['Laplace noise applied with epsilon=2.0'],
  },
  applyResult: {
    updatedConfig: { ...BASE_CONFIG, seed: 99 },
    countsByKind: { curves: 1, categories: 1, autoPii: 1 },
    appliedSummaries: ['Applied LOGNORMAL curve to PUBLIC.ORDERS.TOTAL_AMOUNT'],
    remainingIssues: [
      {
        severity: 'WARNING',
        code: 'K_ANON_OMIT',
        table: 'PUBLIC.ORDERS',
        column: 'STATUS',
        ruleType: 'CATEGORY_WEIGHTS',
        message: 'Low-frequency category omitted by k-anonymity',
        precedenceNote: null,
        quickFix: null,
      },
    ],
  },
};

describe('ZeroPiiProfilerModal', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('imports a profile.json, previews stats & table breakdown, recomputes dirty options, and applies to draft', async () => {
    const user = userEvent.setup();
    const onApplyDraft = vi.fn();
    const onClose = vi.fn();

    const importSpy = vi.spyOn(api, 'importStatisticalProfile').mockResolvedValue(SAMPLE_PROFILE_RESPONSE);

    render(
      <MantineProvider env="test">
        <ZeroPiiProfilerModal
          opened
          workspace="shop"
          dataSources={DATA_SOURCES}
          tables={TABLES}
          config={BASE_CONFIG}
          canEdit
          onApplyDraft={onApplyDraft}
          onClose={onClose}
        />
      </MantineProvider>
    );

    expect(await screen.findByText('Zero-PII Statistical Profiler')).toBeVisible();

    // Switch to Air-Gapped Import tab
    await user.click(screen.getByRole('tab', { name: /Import profile\.json/i }));

    // Invalid JSON shows validation error
    const textarea = screen.getByLabelText(/Or paste profile\.json/i);
    await user.click(textarea);
    await user.paste('not valid json');
    await user.click(screen.getByRole('button', { name: /Inspect & Preview Profile/i }));
    expect(await screen.findByRole('alert')).toHaveTextContent(/Invalid profile\.json/i);

    // Valid profile.json succeeds and renders ProfilerResultsPreview
    await user.clear(textarea);
    await user.click(textarea);
    await user.paste(JSON.stringify(SAMPLE_PROFILE_RESPONSE.profile));
    await user.click(screen.getByRole('button', { name: /Inspect & Preview Profile/i }));

    expect(await screen.findByText('Zero raw rows stored')).toBeVisible();
    expect(screen.getByText(/1 PII histogram\(s\) suppressed/i)).toBeVisible();
    expect(screen.getByText(/Validation preview: 0 error\(s\), 1 warning\(s\)/i)).toBeVisible();
    expect(screen.getByText(/Laplace noise applied/i)).toBeVisible();

    // Expand table accordion to inspect profiled columns
    await user.click(screen.getByRole('button', { name: /PUBLIC\.ORDERS/i }));
    await waitFor(() => expect(screen.getByText('TOTAL_AMOUNT')).toBeVisible());
    expect(screen.getByText('LOGNORMAL (94%)')).toBeVisible();
    expect(screen.getByText('PII · EMAIL')).toBeVisible();
    expect(screen.getByText('3 cats')).toBeVisible();

    // Toggle an apply option -> marks optionsDirty and recomputes on Apply
    await user.click(screen.getByLabelText('Copy & Mask policy'));
    expect(screen.getByText(/Options updated — counts will recompute cleanly/i)).toBeVisible();

    await user.click(screen.getByRole('button', { name: /Apply to Project Draft/i }));

    await waitFor(() => expect(importSpy).toHaveBeenCalledTimes(2));
    expect(onApplyDraft).toHaveBeenCalledWith(
      SAMPLE_PROFILE_RESPONSE.applyResult.updatedConfig,
      SAMPLE_PROFILE_RESPONSE.applyResult.remainingIssues,
      expect.stringContaining('Applied 3 profiled rule(s)')
    );
    expect(onClose).toHaveBeenCalledTimes(1);
  });

  it('profiles a live JDBC database and allows returning to source tabs', async () => {
    const user = userEvent.setup();
    const jdbcSpy = vi.spyOn(api, 'profileJdbcZeroPii').mockResolvedValue(SAMPLE_PROFILE_RESPONSE);

    render(
      <MantineProvider env="test">
        <ZeroPiiProfilerModal
          opened
          workspace="shop"
          dataSources={DATA_SOURCES}
          tables={TABLES}
          config={BASE_CONFIG}
          canEdit
          onApplyDraft={vi.fn()}
          onClose={vi.fn()}
        />
      </MantineProvider>
    );

    await user.click(screen.getByRole('tab', { name: /Live Database/i }));
    await user.type(screen.getByLabelText(/JDBC URL/i), 'jdbc:postgresql://localhost:5432/shop');
    await user.type(screen.getByLabelText('Username'), 'ro_user');
    await user.type(screen.getByLabelText(/Schemas/i), 'public, sales');
    await user.click(screen.getByRole('button', { name: /Run Zero-PII Profile/i }));

    await waitFor(() =>
      expect(jdbcSpy).toHaveBeenCalledWith(
        'shop',
        expect.objectContaining({
          connection: expect.objectContaining({
            jdbcUrl: 'jdbc:postgresql://localhost:5432/shop',
            username: 'ro_user',
            schemas: ['public', 'sales'],
          }),
          save: false,
        }),
        expect.any(AbortSignal)
      )
    );

    expect(await screen.findByText('Tables Profiled')).toBeVisible();

    // Reset back to source tabs
    await user.click(screen.getByRole('button', { name: /Profile another source/i }));
    expect(await screen.findByRole('tab', { name: /Local CSV \/ Parquet/i })).toBeVisible();
  });

  it('profiles local CSV/Parquet 100% in-browser with 0 bytes uploaded when WebAssembly is available', async () => {
    const user = userEvent.setup();
    const wasmProfile = {
      ...SAMPLE_PROFILE_RESPONSE.profile,
      sourceKind: 'BROWSER_WASM',
      privacyEnvelope: {
        trustTier: 'CLIENT_SELF_ATTESTED_ZCDP' as const,
        algorithmVersion: 'zcdp-cks20-v1',
        zcdpReceipt: {
          rhoTotal: 0.0675,
          rhoSpent: 0.05,
          delta: 1e-6,
          effectiveEpsilon: 1.71,
          queryCount: 8,
          mechanism: 'CKS20_DISCRETE_GAUSSIAN+JOINT_EXP_QUANTILES',
        },
      },
    };
    const browserMod = await import('../wasm/browserProfiler');
    const browserSpy = vi.spyOn(browserMod, 'profileFilesInBrowser').mockResolvedValue(wasmProfile);
    const importSpy = vi
      .spyOn(api, 'importStatisticalProfile')
      .mockResolvedValue({ ...SAMPLE_PROFILE_RESPONSE, profile: wasmProfile });
    const serverCsvSpy = vi.spyOn(api, 'profileCsvZeroPii');

    render(
      <MantineProvider env="test">
        <ZeroPiiProfilerModal
          opened
          workspace="shop"
          dataSources={DATA_SOURCES}
          tables={TABLES}
          config={BASE_CONFIG}
          canEdit
          onApplyDraft={vi.fn()}
          onClose={vi.fn()}
        />
      </MantineProvider>
    );

    expect(screen.getAllByText('100% In-Browser · 0 Bytes Uploaded').length).toBeGreaterThanOrEqual(1);

    // Toggle Differential Privacy switch off and back on inside ProfilerPrivacyControls
    const csvPanel = screen.getByRole('tabpanel', { name: /Local CSV \/ Parquet/i });
    const dpSwitch = within(csvPanel).getByLabelText(/Enable Differential Privacy/i);
    await user.click(dpSwitch);
    expect(dpSwitch).not.toBeChecked();
    await user.click(dpSwitch);
    expect(dpSwitch).toBeChecked();

    const fileInput = document.querySelector('input[type="file"]') as HTMLInputElement;
    const pqFile = new File([new Uint8Array([0x50, 0x41, 0x52, 0x31])], 'orders.parquet', {
      type: 'application/octet-stream',
    });
    await user.upload(fileInput, pqFile);

    await user.click(screen.getByRole('button', { name: /Profile Locally \(0 Bytes Uploaded\)/i }));

    await waitFor(() => expect(browserSpy).toHaveBeenCalledTimes(1));
    expect(serverCsvSpy).not.toHaveBeenCalled();
    expect(importSpy).toHaveBeenCalledWith(
      'shop',
      expect.objectContaining({
        profile: expect.objectContaining({ sourceKind: 'BROWSER_WASM' }),
      }),
      expect.any(AbortSignal)
    );
    expect(await screen.findByText('CLIENT_SELF_ATTESTED_ZCDP')).toBeVisible();
  });

  it('falls back to server-side CSV profiling when WebAssembly is unavailable', async () => {
    const user = userEvent.setup();
    vi.stubGlobal('WebAssembly', undefined);
    const csvSpy = vi.spyOn(api, 'profileCsvZeroPii').mockResolvedValue(SAMPLE_PROFILE_RESPONSE);

    try {
      render(
        <MantineProvider env="test">
          <ZeroPiiProfilerModal
            opened
            workspace="shop"
            dataSources={DATA_SOURCES}
            tables={TABLES}
            config={BASE_CONFIG}
            canEdit
            onApplyDraft={vi.fn()}
            onClose={vi.fn()}
          />
        </MantineProvider>
      );

      const fileInput = document.querySelector('input[type="file"]') as HTMLInputElement;
      const csvFile = new File(['ORDER_ID,TOTAL_AMOUNT\n1,42.50\n'], 'orders.csv', { type: 'text/csv' });
      await user.upload(fileInput, csvFile);

      await user.click(screen.getByRole('button', { name: /Profile CSV on Server \(No Raw Storage\)/i }));

      await waitFor(() =>
        expect(csvSpy).toHaveBeenCalledWith(
          'shop',
          [csvFile],
          expect.objectContaining({ differentialPrivacyEnabled: true, kAnonymityThreshold: 5 }),
          expect.objectContaining({ applyCurves: true }),
          null,
          BASE_CONFIG,
          expect.any(AbortSignal)
        )
      );
      expect(await screen.findByText('Zero raw rows stored')).toBeVisible();
    } finally {
      vi.unstubAllGlobals();
    }
  });
});
