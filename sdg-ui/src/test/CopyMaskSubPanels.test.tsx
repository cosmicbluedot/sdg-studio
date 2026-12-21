import { useState } from 'react';
import { MantineProvider } from '@mantine/core';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api';
import { FpeTesterModal } from '../components/copyMask/FpeTesterModal';
import { SmartSubsetPanel } from '../components/copyMask/SmartSubsetPanel';
import type { ProjectConfig, SubsetConfig, TableDef } from '../types';

const ORDERS_TABLE: TableDef = {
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

const AUDIT_NO_PK: TableDef = {
  id: { dataSource: null, schema: 'CORE', name: 'AUDIT_LOG' },
  columns: [
    {
      name: 'MSG',
      rawSqlType: 'VARCHAR',
      logicalType: 'VARCHAR',
      length: 100,
      precision: null,
      scale: null,
      nullable: true,
      defaultExpression: null,
      identity: false,
      computed: false,
      temporal: false,
    },
  ],
  primaryKeyColumns: [],
  foreignKeys: [],
  checkConstraints: [],
};

const CONFIG: ProjectConfig = {
  name: 'shop',
  dialect: 'POSTGRESQL',
  locale: 'en-US',
  seed: 42,
  defaultRows: 100,
  edgeCaseRate: 0.05,
  chunkCommitSize: 1000,
  ddlFiles: [],
  tables: {},
};

function SubsetHarness({
  initialSubset = null,
  sourceUrl = 'jdbc:postgresql://src:5432/shop',
}: {
  initialSubset?: SubsetConfig | null;
  sourceUrl?: string;
}) {
  const [subset, setSubset] = useState<SubsetConfig | null>(initialSubset);
  return (
    <MantineProvider env="test">
      <SmartSubsetPanel
        workspace="shop"
        scopedTables={[ORDERS_TABLE, AUDIT_NO_PK]}
        config={CONFIG}
        subset={subset}
        sourceUrl={sourceUrl}
        sourceUser="ro"
        sourcePass="pw"
        sourceDialect="POSTGRESQL"
        seed={42}
        onChange={setSubset}
      />
    </MantineProvider>
  );
}

describe('SmartSubsetPanel', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('enables subsetting, switches sampling modes, edits filters/switches/limits, and runs offline plan + live estimate', async () => {
    const planSpy = vi.spyOn(api, 'planSubset').mockResolvedValue({
      anchorTable: 'CORE.ORDERS',
      mode: 'PERCENT',
      hasSelfReferences: true,
      hasCycles: true,
      edges: [],
      warnings: ['Audit table excluded'],
      tables: [
        {
          table: 'CORE.ORDERS',
          role: 'ANCHOR',
          depth: 0,
          hasPrimaryKey: true,
          primaryKeyColumns: ['ID'],
          reason: 'Anchor root',
        },
        {
          table: 'CORE.ITEMS',
          role: 'DOWNWARD_CHILD',
          depth: 1,
          hasPrimaryKey: true,
          primaryKeyColumns: ['ID'],
          reason: 'Child FK',
        },
        {
          table: 'CORE.CUSTOMERS',
          role: 'UPWARD_PARENT',
          depth: 1,
          hasPrimaryKey: true,
          primaryKeyColumns: ['ID'],
          reason: 'Parent FK',
        },
        {
          table: 'CORE.COUNTRIES',
          role: 'FULL_COPY',
          depth: 0,
          hasPrimaryKey: true,
          primaryKeyColumns: ['ID'],
          reason: 'Reference table',
        },
        {
          table: 'CORE.SHARED',
          role: 'DOWNWARD_AND_UPWARD',
          depth: 1,
          hasPrimaryKey: true,
          primaryKeyColumns: ['ID'],
          reason: 'Both directions',
        },
        {
          table: 'CORE.OTHER',
          role: 'UNKNOWN',
          depth: 2,
          hasPrimaryKey: false,
          primaryKeyColumns: [],
          reason: 'Fallback role',
        },
      ],
    });

    const estimateSpy = vi.spyOn(api, 'estimateSubset').mockResolvedValue({
      anchorTable: 'CORE.ORDERS',
      mode: 'PERCENT',
      totalSelectedRows: 50,
      totalSourceRows: 1000,
      reductionPct: 95.0,
      zeroOrphanGuaranteed: true,
      hasSelfReferences: false,
      hasCycles: false,
      truncatedTables: [],
      warnings: [],
      tables: [
        {
          table: 'CORE.ORDERS',
          role: 'ANCHOR',
          depth: 0,
          hasPrimaryKey: true,
          primaryKeyColumns: ['ID'],
          reason: '5% reservoir sample',
        },
      ],
      selectedRowCounts: { 'CORE.ORDERS': 50 },
      sourceRowCounts: { 'CORE.ORDERS': 1000 },
    });

    render(<SubsetHarness />);

    // Enable smart subsetting
    fireEvent.click(screen.getByLabelText('Enable Smart Relational Subsetting'));
    expect(screen.getByText('Active · CORE.ORDERS')).toBeVisible();

    // Switch sampling modes: ROW_COUNT and WHERE_ONLY and back to PERCENT
    fireEvent.click(screen.getByText('Row Count'));
    expect(screen.getByLabelText('Target Anchor Rows')).toBeVisible();
    fireEvent.click(screen.getByText('WHERE Only'));
    expect(screen.getByLabelText('Max Anchor Rows Cap')).toBeVisible();
    fireEvent.click(screen.getByText('% of Anchor'));
    expect(screen.getByLabelText('Anchor Sample (%)')).toBeVisible();

    // Update WHERE clause and switches
    fireEvent.change(screen.getByLabelText('Optional Anchor SQL WHERE Filter'), {
      target: { value: "tenant_id = 'ACME'" },
    });
    fireEvent.click(screen.getByLabelText('Include child descendants (downward)'));
    fireEvent.click(screen.getByLabelText('Include required parents (upward fixpoint)'));
    fireEvent.click(screen.getByLabelText('Include self-referencing ancestors'));

    // Preview offline plan
    fireEvent.click(screen.getByRole('button', { name: /Preview Graph Plan/i }));
    await waitFor(() => expect(planSpy).toHaveBeenCalledTimes(1));
    expect(await screen.findByText(/6 table\(s\) in insert order/)).toBeVisible();
    expect(screen.getByText('Self-ref root-first order')).toBeVisible();
    expect(screen.getByText('Cycle fixpoint closure')).toBeVisible();
    expect(screen.getByText(/Audit table excluded/)).toBeVisible();

    // Estimate live row counts
    fireEvent.click(screen.getByRole('button', { name: /Estimate Live Row Counts/i }));
    await waitFor(() => expect(estimateSpy).toHaveBeenCalledTimes(1));
    expect(await screen.findByText(/95\.0% reduction/)).toBeVisible();
    expect(screen.getByText('Zero-orphan guaranteed')).toBeVisible();
  });

  it('shows anchor-missing-PK error and API failure alerts cleanly', async () => {
    vi.spyOn(api, 'planSubset').mockRejectedValue(new Error('Schema graph error'));
    vi.spyOn(api, 'estimateSubset').mockRejectedValue(new Error('JDBC timeout'));

    const { rerender } = render(
      <SubsetHarness initialSubset={{ enabled: true, anchorTable: 'CORE.AUDIT_LOG', mode: 'PERCENT' }} />
    );
    expect(screen.getByText('Anchor table must declare a PRIMARY KEY')).toBeVisible();
    expect(screen.getByRole('button', { name: /Preview Graph Plan/i })).toBeDisabled();

    // Rerender with valid PK table and test error alerts
    rerender(
      <MantineProvider env="test">
        <SmartSubsetPanel
          workspace="shop2"
          scopedTables={[ORDERS_TABLE]}
          config={CONFIG}
          subset={{ enabled: true, anchorTable: 'CORE.ORDERS', mode: 'PERCENT' }}
          sourceUrl="jdbc:postgresql://src:5432/shop"
          sourceUser="ro"
          sourcePass="pw"
          seed={42}
          onChange={vi.fn()}
        />
      </MantineProvider>
    );

    fireEvent.click(screen.getByRole('button', { name: /Preview Graph Plan/i }));
    expect(await screen.findByRole('alert')).toHaveTextContent(/Schema graph error/);

    fireEvent.click(screen.getByRole('button', { name: /Estimate Live Row Counts/i }));
    expect(await screen.findByRole('alert')).toHaveTextContent(/JDBC timeout/);
  });
});

describe('FpeTesterModal', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('switches FPE strategies, adjusts options, runs preview, displays results, and handles empty/API errors', async () => {
    const previewSpy = vi.spyOn(api, 'previewFpe').mockResolvedValue({
      strategy: 'FPE_CREDIT_CARD',
      reversible: true,
      effectiveTweak: 'CARD_DOMAIN',
      collisionFreeInSample: true,
      rows: [
        {
          original: '4111-1111-1111-1111',
          masked: '4111-1198-7654-3210',
          decrypted: '4111-1111-1111-1111',
          formatPreserved: true,
          roundTripOk: true,
          luhnValid: true,
          ibanValid: null,
        },
      ],
    });
    const onClose = vi.fn();

    render(
      <MantineProvider env="test">
        <FpeTesterModal
          opened
          workspace="shop"
          seed={42}
          maskSecret="salt"
          initialStrategy="FPE_CREDIT_CARD"
          initialConfig={{ tweak: 'CARD_DOMAIN', preservePrefix: 6 }}
          onClose={onClose}
        />
      </MantineProvider>
    );

    const dialog = await screen.findByRole('dialog');
    expect(within(dialog).getByLabelText(/Recompute valid Luhn check digit/i)).toBeVisible();

    // Update tweak & check digit switch
    fireEvent.change(within(dialog).getByLabelText(/Tweak \/ Domain/i), { target: { value: 'NEW_TWEAK' } });
    fireEvent.click(within(dialog).getByLabelText(/Recompute valid Luhn check digit/i));

    // Empty samples shows validation error
    const textarea = within(dialog).getByLabelText(/Sample Inputs/i);
    fireEvent.change(textarea, { target: { value: '   \n  ' } });
    fireEvent.click(within(dialog).getByRole('button', { name: /Run Preview/i }));
    expect(await within(dialog).findByRole('alert')).toHaveTextContent(/Enter at least one sample value/i);

    // Valid samples calls api.previewFpe and renders table badges
    fireEvent.change(textarea, { target: { value: '4111-1111-1111-1111' } });
    fireEvent.click(within(dialog).getByRole('button', { name: /Run Preview/i }));
    await waitFor(() => expect(previewSpy).toHaveBeenCalledTimes(1));
    expect(await within(dialog).findByText('Reversible bijection')).toBeVisible();
    expect(within(dialog).getByText('0 collisions in sample')).toBeVisible();
    expect(within(dialog).getByText('Luhn ✓')).toBeVisible();
    expect(within(dialog).getByText('Round-trip ✓')).toBeVisible();

    // Switch to FPE_INTEGER to render Min/Max fields and test error path
    const stratInput = within(dialog).getByRole('textbox', { name: 'Masking Strategy' });
    fireEvent.click(stratInput);
    fireEvent.click(screen.getByRole('option', { name: /FPE · Integer ID/i }));
    expect(within(dialog).getByLabelText(/Min Value/i)).toBeVisible();

    // Switch to FPE_IBAN and EMAIL (non-FPE)
    fireEvent.click(stratInput);
    fireEvent.click(screen.getByRole('option', { name: /FPE · IBAN/i }));
    expect(within(dialog).getByLabelText(/Recompute valid ISO 7064/i)).toBeVisible();

    fireEvent.click(stratInput);
    fireEvent.click(screen.getByRole('option', { name: /Email \(@example\.test\)/i }));
    previewSpy.mockRejectedValueOnce(new Error('FPE error'));
    fireEvent.click(within(dialog).getByRole('button', { name: /Run Preview/i }));
    expect(await within(dialog).findByRole('alert')).toHaveTextContent(/FPE error/);

    fireEvent.click(within(dialog).getByRole('button', { name: 'Close' }));
    expect(onClose).toHaveBeenCalledTimes(1);
  });
});
