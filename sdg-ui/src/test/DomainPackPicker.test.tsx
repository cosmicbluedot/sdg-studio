import { MantineProvider } from '@mantine/core';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api';
import { TemplatesView } from '../components/TemplatesView';
import type { DomainPackSummary, ProjectConfig, SchemaResponse } from '../types';

const SCHEMA: SchemaResponse = {
  workspace: 'fintech-demo',
  dialect: 'POSTGRESQL',
  dataSources: [],
  tables: [],
  plan: { insertOrder: [], deleteOrder: [], deferredCycleUpdates: [] },
  validationIssues: [],
  diff: null,
};

const BASE_CONFIG: ProjectConfig = {
  name: 'fintech-demo',
  dialect: 'POSTGRESQL',
  locale: 'en-US',
  seed: 42,
  defaultRows: 100,
  edgeCaseRate: 0.05,
  chunkCommitSize: 1000,
  ddlFiles: [],
  tables: {},
};

const SAMPLE_PACKS: DomainPackSummary[] = [
  {
    id: 'BANKING_LEDGER',
    slug: 'banking-ledger',
    name: 'Banking Ledger',
    domain: 'Finance',
    description: 'Double-entry ledger balances, FX pairs, and market holiday calendar.',
    highlights: ['Running balance state accumulator', 'FX_BALANCED_PAIRS sibling splits'],
    tables: ['ACCOUNTS', 'LEDGER_ENTRIES'],
    holidayPresets: ['NYSE', 'TARGET2'],
    ruleCount: 6,
  },
  {
    id: 'HEALTHCARE_CLAIMS',
    slug: 'healthcare-claims',
    name: 'Healthcare Claims',
    domain: 'Healthcare',
    description: 'Clinical claims lifecycle and soft-delete cascades.',
    highlights: ['Claim adjudication state machine'],
    tables: ['PATIENTS', 'CLAIMS'],
    holidayPresets: ['US_FEDERAL'],
    ruleCount: 4,
  },
  {
    id: 'INSURANCE_POLICY',
    slug: 'insurance-policy',
    name: 'Insurance Policy',
    domain: 'Insurance',
    description: 'Non-overlapping policy coverage windows and tiered deductibles.',
    highlights: ['Non-overlapping coverage intervals'],
    tables: ['POLICIES', 'ENDORSEMENTS'],
    holidayPresets: [],
    ruleCount: 5,
  },
  {
    id: 'RETAIL_INVENTORY',
    slug: 'retail-inventory',
    name: 'Retail Inventory',
    domain: 'Retail',
    description: 'Warehouse SKU stock drift and order fulfillment splits.',
    highlights: ['Inventory balance accumulator'],
    tables: ['SKUS', 'STOCK_MOVES'],
    holidayPresets: ['UK_BANK'],
    ruleCount: 4,
  },
  {
    id: 'TELCO_CDR',
    slug: 'telco-cdr',
    name: 'Telco CDR',
    domain: 'Telecom',
    description: 'Call detail records with tiered rating brackets.',
    highlights: ['TIERED_BRACKET usage rating'],
    tables: ['SUBSCRIBERS', 'CALL_RECORDS'],
    holidayPresets: [],
    ruleCount: 3,
  },
];

describe('DomainPackPickerDrawer via TemplatesView', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('lazy-loads DomainPackPickerDrawer, lists all 5 packs, toggles overwrite, and applies pack + refreshes config', async () => {
    let resolveList!: (v: { packs: DomainPackSummary[] }) => void;
    const listSpy = vi.spyOn(api, 'listPacks').mockImplementation(
      () =>
        new Promise((resolve) => {
          resolveList = resolve;
        })
    );
    const updatedConfig: ProjectConfig = {
      ...BASE_CONFIG,
      holidayCalendar: { presets: ['NYSE', 'TARGET2'] },
    };
    const applySpy = vi.spyOn(api, 'applyPack').mockResolvedValue({
      packId: 'BANKING_LEDGER',
      packName: 'Banking Ledger',
      tablesUpdated: 2,
      rulesAdded: 6,
      rulesOverwritten: 0,
      appliedSummaries: ['Set project holidayCalendar'],
      saved: true,
      version: 2,
      config: updatedConfig,
      issues: [],
    });
    const onConfigChange = vi.fn();
    const onRefreshProject = vi.fn().mockResolvedValue(undefined);

    render(
      <MantineProvider env="test">
        <TemplatesView
          schema={SCHEMA}
          config={BASE_CONFIG}
          isDirty={false}
          canEdit
          onConfigChange={onConfigChange}
          onSaveConfig={vi.fn().mockResolvedValue(undefined)}
          onRevertConfig={vi.fn()}
          onRefreshProject={onRefreshProject}
        />
      </MantineProvider>
    );

    expect(listSpy).not.toHaveBeenCalled();

    fireEvent.click(screen.getByRole('button', { name: /Domain Packs/i }));

    expect(await screen.findByRole('status', { name: 'Loading domain packs' }, { timeout: 10_000 })).toBeVisible();
    resolveList({ packs: SAMPLE_PACKS });

    expect(await screen.findByText('Banking Ledger', {}, { timeout: 10_000 })).toBeVisible();
    expect(screen.getByText('Healthcare Claims')).toBeVisible();
    expect(screen.getByText('Insurance Policy')).toBeVisible();
    expect(screen.getByText('Retail Inventory')).toBeVisible();
    expect(screen.getByText('Telco CDR')).toBeVisible();
    expect(screen.getByText('Running balance state accumulator')).toBeVisible();
    expect(screen.getByText('Calendar: NYSE')).toBeVisible();
    expect(listSpy).toHaveBeenCalledTimes(1);

    // Filter packs and toggle overwrite
    fireEvent.change(screen.getByLabelText('Filter domain packs'), { target: { value: 'Banking' } });
    expect(screen.queryByText('Telco CDR')).not.toBeInTheDocument();

    fireEvent.click(screen.getByRole('switch', { name: /Overwrite existing column & table rules/i }));
    fireEvent.click(screen.getByRole('button', { name: /Apply Pack: Banking Ledger/i }));

    await waitFor(() => {
      expect(applySpy).toHaveBeenCalledWith('fintech-demo', {
        packId: 'BANKING_LEDGER',
        overwriteExisting: true,
        save: true,
      });
      expect(onRefreshProject).toHaveBeenCalledTimes(1);
    });
  });

  it('disables Apply Pack for read-only users and handles listPacks failure with Retry', async () => {
    const listSpy = vi
      .spyOn(api, 'listPacks')
      .mockRejectedValueOnce(new Error('Network offline'))
      .mockResolvedValueOnce({ packs: SAMPLE_PACKS });

    render(
      <MantineProvider env="test">
        <TemplatesView
          schema={SCHEMA}
          config={BASE_CONFIG}
          isDirty={false}
          canEdit={false}
          onConfigChange={vi.fn()}
          onSaveConfig={vi.fn().mockResolvedValue(undefined)}
          onRevertConfig={vi.fn()}
        />
      </MantineProvider>
    );

    fireEvent.click(screen.getByRole('button', { name: /Domain Packs/i }));
    expect(await screen.findByText(/Network offline/i, {}, { timeout: 10_000 })).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: 'Retry' }));
    expect(await screen.findByText('Banking Ledger', {}, { timeout: 10_000 })).toBeVisible();
    expect(listSpy).toHaveBeenCalledTimes(2);
    expect(screen.getByRole('button', { name: /Apply Pack: Banking Ledger/i })).toBeDisabled();
  });
});
