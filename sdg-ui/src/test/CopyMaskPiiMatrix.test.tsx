import { MantineProvider } from '@mantine/core';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { useState } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api';
import type { PiiPolicyReport } from '../api/runsApi';
import { CopyMaskView } from '../components/CopyMaskView';
import { CopyMaskPiiMatrix } from '../components/copyMask/CopyMaskPiiMatrix';
import type { DataSourceConfig, ProjectConfig, TableDef } from '../types';

const MIXED_POLICY_REPORT: PiiPolicyReport = {
  totalTablesEvaluated: 3,
  detectedPiiColumns: 7,
  maskedColumns: 4,
  exemptedColumns: 1,
  unmaskedBlockers: 2,
  fkDriftWarnings: 1,
  passed: false,
  passedStrict: false,
  findings: [
    {
      table: 'pg::CORE.CUSTOMERS',
      column: 'SSN',
      piiCategory: 'GOVERNMENT_ID',
      detectedStrategy: 'FPE_SSN',
      configuredStrategy: 'FPE_SSN',
      exempted: false,
      exemptionReason: null,
      fkCoherenceDrift: false,
      fkCoherenceDetail: null,
      status: 'MASKED_FPE',
    },
    {
      table: 'pg::CORE.CUSTOMERS',
      column: 'EMAIL',
      piiCategory: 'EMAIL_ADDRESS',
      detectedStrategy: 'EMAIL',
      configuredStrategy: null,
      exempted: false,
      exemptionReason: null,
      fkCoherenceDrift: false,
      fkCoherenceDetail: null,
      status: 'UNMASKED_BLOCKER',
    },
    {
      table: 'pg::CORE.CUSTOMERS',
      column: 'ZIP_CODE',
      piiCategory: 'PHYSICAL_ADDRESS',
      detectedStrategy: 'ZIP',
      configuredStrategy: null,
      exempted: true,
      exemptionReason: 'DPO-2026-04: Geo analytics',
      fkCoherenceDrift: false,
      fkCoherenceDetail: null,
      status: 'EXEMPTED',
    },
    {
      table: 'pg::CORE.CUSTOMERS',
      column: 'ACCOUNT_NUM',
      piiCategory: 'FINANCIAL_IDENTIFIER',
      detectedStrategy: 'ACCOUNT_CODE',
      configuredStrategy: 'HASH_PRESERVE_FORMAT',
      exempted: false,
      exemptionReason: null,
      fkCoherenceDrift: false,
      fkCoherenceDetail: null,
      status: 'MASKED_HMAC',
    },
    {
      table: 'pg::CORE.CUSTOMERS',
      column: 'NOTES',
      piiCategory: 'FREE_TEXT_PII',
      detectedStrategy: 'TEXT_REDACT',
      configuredStrategy: 'TEXT_REDACT',
      exempted: false,
      exemptionReason: null,
      fkCoherenceDrift: false,
      fkCoherenceDetail: null,
      status: 'MASKED_SYNTHETIC',
    },
    {
      table: 'pg::CORE.ORDERS',
      column: 'CUSTOMER_EMAIL',
      piiCategory: 'EMAIL_ADDRESS',
      detectedStrategy: 'EMAIL',
      configuredStrategy: 'EMAIL',
      exempted: false,
      exemptionReason: null,
      fkCoherenceDrift: true,
      fkCoherenceDetail: 'FK fk_orders_email: child CORE.ORDERS.CUSTOMER_EMAIL differs from CORE.CUSTOMERS.EMAIL',
      status: 'FK_DRIFT_WARNING',
    },
    {
      table: 'pg::CORE.PAYMENTS',
      column: 'CARD_NUM',
      piiCategory: 'FINANCIAL_IDENTIFIER',
      detectedStrategy: 'FPE_CREDIT_CARD',
      configuredStrategy: null,
      exempted: false,
      exemptionReason: null,
      fkCoherenceDrift: false,
      fkCoherenceDetail: null,
      status: 'UNMASKED_BLOCKER',
    },
  ],
};

const DATA_SOURCES: DataSourceConfig[] = [
  { id: 'pg', name: 'Postgres Prod', dialect: 'POSTGRESQL', jdbcUrl: 'jdbc:postgresql://src:5432/app', ddlFiles: [] },
];

const TABLES: TableDef[] = [
  {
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
    ],
    primaryKeyColumns: ['CUSTOMER_ID'],
    foreignKeys: [],
    checkConstraints: [],
  },
  {
    id: { dataSource: 'pg', schema: 'CORE', name: 'PAYMENTS' },
    columns: [
      {
        name: 'PAYMENT_ID',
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
    ],
    primaryKeyColumns: ['PAYMENT_ID'],
    foreignKeys: [],
    checkConstraints: [],
  },
];

const INITIAL_CONFIG: ProjectConfig = {
  name: 'billing',
  dialect: 'POSTGRESQL',
  locale: 'en-US',
  seed: 42,
  defaultRows: 100,
  edgeCaseRate: 0.05,
  chunkCommitSize: 1000,
  ddlFiles: [],
  projectTables: [],
  tables: {},
  masking: {
    fkMode: 'FK_COHERENT',
    preserveSourceIds: true,
    defaultMaxRowsPerTable: 5000,
    batchCommitSize: 2000,
    parallelism: 4,
    includedTables: [],
    tables: {},
  },
};

function Step2Harness({ canEditPolicy = true }: { canEditPolicy?: boolean }) {
  const [cfg, setCfg] = useState(INITIAL_CONFIG);
  return (
    <MantineProvider env="test">
      <CopyMaskView
        workspace="billing"
        dataSources={DATA_SOURCES}
        tables={TABLES}
        config={cfg}
        isDirty={false}
        canEditPolicy={canEditPolicy}
        canRun={true}
        onConfigChange={setCfg}
        onSaveConfig={vi.fn().mockResolvedValue(undefined)}
        onRevertConfig={vi.fn()}
      />
    </MantineProvider>
  );
}

describe('CopyMaskPiiMatrix', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('renders Table x PII Category matrix with FF1, HMAC, Masked, Exempted, Unmasked Blocker, and FK Drift cells', () => {
    const onSelectTable = vi.fn();
    const onAutoMask = vi.fn();

    render(
      <MantineProvider env="test">
        <CopyMaskPiiMatrix
          report={MIXED_POLICY_REPORT}
          activeTable="pg::CORE.CUSTOMERS"
          knownTables={['pg::CORE.CUSTOMERS', 'pg::CORE.ORDERS', 'pg::CORE.PAYMENTS']}
          canEdit={true}
          onSelectTable={onSelectTable}
          onAutoMaskUnmasked={onAutoMask}
        />
      </MantineProvider>
    );

    expect(screen.getByText('PII Coverage Matrix')).toBeVisible();
    expect(screen.getByRole('alert')).toHaveTextContent(
      /Copy & Mask execute is blocked until unmasked PII columns are masked or exempted/i
    );

    const matrixTable = screen.getByRole('table', { name: /Table by PII category coverage/i });
    expect(within(matrixTable).getByText('Direct IDs')).toBeVisible();
    expect(within(matrixTable).getByText('Quasi-IDs')).toBeVisible();
    expect(within(matrixTable).getByText('Financial')).toBeVisible();
    expect(within(matrixTable).getByText('Other / Free-Text')).toBeVisible();
    expect(within(matrixTable).getByText('FK Coherence')).toBeVisible();

    expect(within(matrixTable).getByText('FF1')).toBeVisible();
    expect(within(matrixTable).getByText('HMAC')).toBeVisible();
    expect(within(matrixTable).getByText('Exempted')).toBeVisible();
    expect(within(matrixTable).getAllByText('Masked').length).toBeGreaterThanOrEqual(1);
    expect(within(matrixTable).getAllByText('✕ 1 Unmasked').length).toBe(2);
    expect(within(matrixTable).getByText('▲ FK Drift')).toBeVisible();

    const ordersBtn = within(matrixTable).getByRole('button', { name: 'CORE.ORDERS' });
    fireEvent.click(ordersBtn);
    expect(onSelectTable).toHaveBeenCalledWith('pg::CORE.ORDERS');
  });

  it('applies detected strategies for all unmasked findings when Auto-Mask Unmasked Columns is clicked', () => {
    const onAutoMask = vi.fn();

    render(
      <MantineProvider env="test">
        <CopyMaskPiiMatrix
          report={MIXED_POLICY_REPORT}
          activeTable="pg::CORE.CUSTOMERS"
          knownTables={['pg::CORE.CUSTOMERS', 'pg::CORE.ORDERS', 'pg::CORE.PAYMENTS']}
          canEdit={true}
          onSelectTable={vi.fn()}
          onAutoMaskUnmasked={onAutoMask}
        />
      </MantineProvider>
    );

    const autoMaskBtn = screen.getByRole('button', { name: /Auto-Mask Unmasked Columns/i });
    expect(autoMaskBtn).toBeEnabled();
    fireEvent.click(autoMaskBtn);

    expect(onAutoMask).toHaveBeenCalledTimes(1);
    expect(onAutoMask).toHaveBeenCalledWith([
      { table: 'pg::CORE.CUSTOMERS', column: 'EMAIL', strategy: 'EMAIL' },
      { table: 'pg::CORE.PAYMENTS', column: 'CARD_NUM', strategy: 'FPE_CREDIT_CARD' },
    ]);
  });

  it('disables Auto-Mask when read-only (canEdit=false) while keeping coverage and blocker status visible', () => {
    const onAutoMask = vi.fn();

    render(
      <MantineProvider env="test">
        <CopyMaskPiiMatrix
          report={MIXED_POLICY_REPORT}
          activeTable="pg::CORE.CUSTOMERS"
          knownTables={['pg::CORE.CUSTOMERS', 'pg::CORE.ORDERS', 'pg::CORE.PAYMENTS']}
          canEdit={false}
          onSelectTable={vi.fn()}
          onAutoMaskUnmasked={onAutoMask}
        />
      </MantineProvider>
    );

    expect(screen.getByRole('alert')).toHaveTextContent(
      /Copy & Mask execute is blocked until unmasked PII columns are masked or exempted/i
    );
    expect(screen.getByText('✕ 2 Unmasked')).toBeVisible();

    const autoMaskBtn = screen.getByRole('button', { name: /Auto-Mask Unmasked Columns/i });
    expect(autoMaskBtn).toBeDisabled();
    fireEvent.click(autoMaskBtn);
    expect(onAutoMask).not.toHaveBeenCalled();
  });

  it('selects clicked matrix table in Step 2 and auto-masks unmasked columns into draft policy', async () => {
    const reportSpy = vi.spyOn(api, 'evaluateCopyMaskPolicyReport').mockImplementation(async (_ws, payload) => {
      const hasEmail = Boolean(payload?.masksByTable?.['pg::CORE.CUSTOMERS']?.EMAIL);
      const hasCard = Boolean(payload?.masksByTable?.['pg::CORE.PAYMENTS']?.CARD_NUM);
      const unmaskedBlockers = (hasEmail ? 0 : 1) + (hasCard ? 0 : 1);
      return {
        totalTablesEvaluated: 2,
        detectedPiiColumns: 2,
        maskedColumns: 2 - unmaskedBlockers,
        exemptedColumns: 0,
        unmaskedBlockers,
        fkDriftWarnings: 0,
        passed: unmaskedBlockers === 0,
        passedStrict: unmaskedBlockers === 0,
        findings: [
          {
            table: 'pg::CORE.CUSTOMERS',
            column: 'EMAIL',
            piiCategory: 'EMAIL_ADDRESS',
            detectedStrategy: 'EMAIL',
            configuredStrategy: hasEmail ? 'EMAIL' : null,
            exempted: false,
            exemptionReason: null,
            fkCoherenceDrift: false,
            fkCoherenceDetail: null,
            status: hasEmail ? 'MASKED_SYNTHETIC' : 'UNMASKED_BLOCKER',
          },
          {
            table: 'pg::CORE.PAYMENTS',
            column: 'CARD_NUM',
            piiCategory: 'FINANCIAL_IDENTIFIER',
            detectedStrategy: 'FPE_CREDIT_CARD',
            configuredStrategy: hasCard ? 'FPE_CREDIT_CARD' : null,
            exempted: false,
            exemptionReason: null,
            fkCoherenceDrift: false,
            fkCoherenceDetail: null,
            status: hasCard ? 'MASKED_FPE' : 'UNMASKED_BLOCKER',
          },
        ],
      };
    });

    render(<Step2Harness canEditPolicy={true} />);

    // Open PII Policy underline tab
    fireEvent.click(screen.getByRole('tab', { name: /PII Policy/i }));
    const matrixTable = await screen.findByRole('table', { name: /Table by PII category coverage/i });

    // Click CORE.PAYMENTS button in the matrix -> selects PAYMENTS table in PII Policy panel below
    fireEvent.click(within(matrixTable).getByRole('button', { name: 'CORE.PAYMENTS' }));
    expect((await screen.findAllByText('CORE.PAYMENTS')).length).toBeGreaterThan(0);
    expect(screen.getByText('CARD_NUM')).toBeVisible();

    // Click Auto-Mask Unmasked Columns -> applies detected strategies, clears blockers, and auto-collapses passing matrix
    fireEvent.click(screen.getByRole('button', { name: /Auto-Mask Unmasked Columns/i }));
    await waitFor(() => expect(screen.getByText('Policy Gate Passing')).toBeVisible());
    expect(screen.queryByRole('alert')).not.toBeInTheDocument();
    expect(screen.getByRole('button', { name: /Expand Matrix/i })).toBeVisible();
    expect(reportSpy).toHaveBeenCalledTimes(2);
  });
});
