import { MantineProvider } from '@mantine/core';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api';
import { DataSourcesView } from '../components/DataSourcesView';
import type { ProjectConfig, SchemaResponse, TableDef } from '../types';

function makeCol(name: string, logicalType = 'VARCHAR') {
  return {
    name,
    rawSqlType: logicalType,
    logicalType,
    length: logicalType === 'VARCHAR' ? 50 : null,
    precision: null,
    scale: null,
    nullable: true,
    defaultExpression: null,
    identity: false,
    computed: false,
    temporal: false,
  };
}

const ACCOUNTS: TableDef = {
  id: { dataSource: 'pg', schema: 'CORE', name: 'ACCOUNTS' },
  columns: [makeCol('ACCOUNT_ID', 'BIGINT'), makeCol('NAME')],
  primaryKeyColumns: ['ACCOUNT_ID'],
  foreignKeys: [],
  checkConstraints: [],
};

const LEDGER: TableDef = {
  id: { dataSource: 'ora', schema: 'FIN', name: 'LEDGER' },
  columns: [makeCol('LEDGER_ID', 'BIGINT'), makeCol('ACCOUNT_ID', 'BIGINT')],
  primaryKeyColumns: ['LEDGER_ID'],
  foreignKeys: [
    {
      name: 'FK_LEDGER_ACCT',
      sourceTable: { dataSource: 'ora', schema: 'FIN', name: 'LEDGER' },
      sourceColumns: ['ACCOUNT_ID'],
      targetTable: { dataSource: 'pg', schema: 'CORE', name: 'ACCOUNTS' },
      targetColumns: ['ACCOUNT_ID'],
      logical: false,
    },
  ],
  checkConstraints: [],
};

const SCHEMA: SchemaResponse = {
  workspace: 'finance',
  dialect: 'POSTGRESQL',
  dataSources: [
    { id: 'pg', name: 'Core PG', dialect: 'POSTGRESQL', ddlFiles: [], jdbcUrl: 'jdbc:postgresql://pg:5432/core' },
    { id: 'ora', name: 'ORACLE', dialect: 'ORACLE', ddlFiles: ['fin.sql'] },
  ],
  tables: [ACCOUNTS, LEDGER],
  plan: { insertOrder: [], deleteOrder: [], deferredCycleUpdates: [] },
  validationIssues: [],
  diff: null,
};

const CONFIG: ProjectConfig = {
  name: 'finance',
  dialect: 'POSTGRESQL',
  locale: 'en-US',
  seed: 42,
  defaultRows: 100,
  edgeCaseRate: 0.05,
  chunkCommitSize: 1000,
  ddlFiles: [],
  projectTables: ['ora::FIN.LEDGER'],
  logicalForeignKeys: [
    {
      name: 'MAP_EXISTING',
      sourceTable: 'ora::FIN.LEDGER',
      sourceColumns: ['LEDGER_ID'],
      targetTable: 'pg::CORE.ACCOUNTS',
      targetColumns: ['ACCOUNT_ID'],
    },
  ],
  tables: {
    'ora::FIN.LEDGER': {
      mode: 'GENERATE',
      columns: {},
      rowInvariants: [{ expression: 'true' }],
      rollups: [{ targetColumn: 'TOTAL', childTable: 'X', childColumn: 'Y', function: 'SUM' }],
    },
  },
};

describe('DataSourcesView & Sources Sections', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('adds/removes data sources, uses Project Scope & All Tables tabs, toggles inline scope, and manages logical mappings', async () => {
    const addDsSpy = vi.spyOn(api, 'addDataSource').mockResolvedValue(SCHEMA);
    const removeDsSpy = vi.spyOn(api, 'removeDataSource').mockResolvedValue(SCHEMA);
    const addMapSpy = vi.spyOn(api, 'addMapping').mockResolvedValue(SCHEMA);
    const removeMapSpy = vi.spyOn(api, 'removeMapping').mockResolvedValue(SCHEMA);

    const onRefresh = vi.fn().mockResolvedValue(undefined);
    const onOpenUploadDdl = vi.fn();
    const onOpenLiveDb = vi.fn();
    const onOpenSmart = vi.fn();
    const onOpenZeroPii = vi.fn();
    const onOpenAutoPii = vi.fn();
    const onOpenViewSynthesis = vi.fn();
    const onOpenScope = vi.fn();
    const onUpdateScope = vi.fn();
    const onSelectTable = vi.fn();

    render(
      <MantineProvider env="test">
        <DataSourcesView
          workspace="finance"
          schema={SCHEMA}
          config={CONFIG}
          canEdit
          onRefresh={onRefresh}
          onOpenUploadDdl={onOpenUploadDdl}
          onOpenLiveDb={onOpenLiveDb}
          onOpenSmartRules={onOpenSmart}
          onOpenZeroPiiProfiler={onOpenZeroPii}
          onOpenAutoPii={onOpenAutoPii}
          onOpenViewSynthesis={onOpenViewSynthesis}
          onOpenScopeModal={onOpenScope}
          onUpdateProjectScope={onUpdateScope}
          onSelectTable={onSelectTable}
        />
      </MantineProvider>
    );

    // Consolidated Accelerate dropdown houses Smart Rules, Zero-PII Profile, Auto-PII Scan, From SQL View, and Bulk Scope
    fireEvent.click(screen.getByRole('button', { name: 'Accelerate' }));
    fireEvent.click(await screen.findByText('Auto-Configure Rules'));
    fireEvent.click(screen.getByRole('button', { name: 'Accelerate' }));
    fireEvent.click(await screen.findByText('Zero-PII Profile'));
    fireEvent.click(screen.getByRole('button', { name: 'Accelerate' }));
    fireEvent.click(await screen.findByText('Auto-PII Scan'));
    fireEvent.click(screen.getByRole('button', { name: 'Accelerate' }));
    fireEvent.click(await screen.findByText('From SQL View'));
    fireEvent.click(screen.getByRole('button', { name: 'Accelerate' }));
    fireEvent.click(await screen.findByText('Bulk Scope'));
    expect(onOpenSmart).toHaveBeenCalledTimes(1);
    expect(onOpenZeroPii).toHaveBeenCalledTimes(1);
    expect(onOpenAutoPii).toHaveBeenCalledTimes(1);
    expect(onOpenViewSynthesis).toHaveBeenCalledTimes(1);
    expect(onOpenScope).toHaveBeenCalledTimes(1);

    fireEvent.click(screen.getAllByRole('button', { name: 'Upload DDL' })[0]);
    fireEvent.click(screen.getAllByRole('button', { name: 'Live DB' })[0]);
    expect(onOpenUploadDdl).toHaveBeenCalledWith('pg');
    expect(onOpenLiveDb).toHaveBeenCalledWith('pg', 'POSTGRESQL');

    // Add Data Source Modal
    fireEvent.click(screen.getByRole('button', { name: 'Add Data Source' }));
    const addDialog = await screen.findByRole('dialog');
    fireEvent.change(within(addDialog).getByLabelText('Display Name'), { target: { value: 'Billing DB' } });
    fireEvent.click(within(addDialog).getByRole('button', { name: 'Add Data Source' }));
    await waitFor(() =>
      expect(addDsSpy).toHaveBeenCalledWith('finance', expect.objectContaining({ id: 'billing-db' }))
    );

    // Remove second data source
    fireEvent.click(screen.getAllByRole('button', { name: 'Remove data source' })[1]);
    await waitFor(() => expect(removeDsSpy).toHaveBeenCalledWith('finance', 'ora'));

    // Project Scope tab shows core + FK parent toggle
    expect(screen.getByRole('tab', { name: /Project Scope \(1 \+ 1 FK\)/i })).toBeVisible();
    const fkSwitch = screen.getByLabelText(/Show \+1 FK Parents/i);
    fireEvent.click(fkSwitch);
    expect(screen.queryByText('ACCOUNTS')).not.toBeInTheDocument();

    // Switch to All Tables tab -> click rule badge, inline pin ACCOUNTS into scope, and switch to List
    fireEvent.click(screen.getByRole('tab', { name: /All Tables \(2\)/i }));
    fireEvent.click(screen.getByText('Row Check (1)'));
    expect(onSelectTable).toHaveBeenCalledWith('ora::FIN.LEDGER', 'row-rules');

    fireEvent.click(screen.getByRole('button', { name: /Add pg::CORE\.ACCOUNTS to scope/i }));
    expect(onUpdateScope).toHaveBeenCalledWith(['ora::FIN.LEDGER', 'pg::CORE.ACCOUNTS']);

    fireEvent.click(screen.getByText('List'));
    fireEvent.click(screen.getAllByRole('button', { name: 'Rules' })[0]);
    expect(onSelectTable).toHaveBeenCalled();

    // Select all rows on page and bulk-add to Project Scope
    fireEvent.click(screen.getByLabelText('Select all tables on this page'));
    fireEvent.click(screen.getByRole('button', { name: /Add Selected to Project Scope/i }));
    expect(onUpdateScope).toHaveBeenLastCalledWith(['ora::FIN.LEDGER', 'pg::CORE.ACCOUNTS']);

    fireEvent.click(screen.getByText('Root Tables'));
    fireEvent.click(screen.getByText('Child Tables'));
    fireEvent.change(screen.getByPlaceholderText(/Search tables/i), { target: { value: 'NOMATCH' } });
    expect(screen.getByText(/No tables match the current filter/i)).toBeVisible();

    // Switch to Mappings tab -> accept suggested mapping, remove existing mapping, open Add Mapping modal
    fireEvent.click(screen.getByRole('tab', { name: /Logical & Cross-DB Mappings/i }));
    expect(screen.getByText('Suggested Cross-Database Links')).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: 'Link' }));
    await waitFor(() => expect(addMapSpy).toHaveBeenCalledTimes(1));

    fireEvent.click(screen.getByRole('button', { name: 'Remove mapping' }));
    await waitFor(() => expect(removeMapSpy).toHaveBeenCalledWith('finance', 'MAP_EXISTING'));

    fireEvent.click(screen.getByRole('button', { name: 'Add Mapping' }));
    const mapDialog = await screen.findByRole('dialog');
    fireEvent.change(within(mapDialog).getByLabelText('Mapping Name'), { target: { value: 'MAP_CUSTOM' } });
    fireEvent.click(within(mapDialog).getByRole('button', { name: 'Cancel' }));
  });

  it('auto-switches to paginated List view for large catalogs and supports wildcard search + page navigation', () => {
    const manyTables: TableDef[] = Array.from({ length: 120 }, (_, i) => ({
      id: {
        dataSource: null,
        schema: i < 60 ? 'BILLING' : 'CLAIMS',
        name: `TBL_${String(i + 1).padStart(3, '0')}`,
      },
      columns: [makeCol('ID', 'BIGINT')],
      primaryKeyColumns: ['ID'],
      foreignKeys: [],
      checkConstraints: [],
    }));

    const largeSchema: SchemaResponse = {
      ...SCHEMA,
      dataSources: [{ id: 'core', name: 'Core DB', dialect: 'POSTGRESQL', ddlFiles: ['core.sql'] }],
      tables: manyTables,
    };

    const unscopedConfig: ProjectConfig = { ...CONFIG, projectTables: [] };
    const onUpdateScope = vi.fn();

    render(
      <MantineProvider env="test">
        <DataSourcesView
          workspace="enterprise-large"
          schema={largeSchema}
          config={unscopedConfig}
          canEdit
          onRefresh={vi.fn().mockResolvedValue(undefined)}
          onOpenUploadDdl={vi.fn()}
          onOpenLiveDb={vi.fn()}
          onUpdateProjectScope={onUpdateScope}
          onSelectTable={vi.fn()}
        />
      </MantineProvider>
    );

    // Defaults to All Tables tab & List mode (>24 tables) showing only 25 rows on page 1; Scope column hidden while unscoped
    expect(screen.getByRole('tab', { name: 'Project Scope (0)' })).toBeVisible();
    expect(screen.queryByText('All active')).not.toBeInTheDocument();
    expect(screen.getByText(/Showing/i)).toHaveTextContent('Showing 1–25 of 120 tables');
    expect(screen.getByText('TBL_001')).toBeVisible();
    expect(screen.queryByText('TBL_030')).not.toBeInTheDocument();

    // Opening Project Scope (0) when unscoped shows clean empty-state explanation instead of duplicating all 120 tables
    fireEvent.click(screen.getByRole('tab', { name: 'Project Scope (0)' }));
    expect(screen.getByText('No Scope Filter Active')).toBeVisible();
    expect(screen.getByText(/All 120 tables are included by default/i)).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: /Browse All 120 Tables/i }));

    // Flip to page 2 -> renders rows 26..50
    fireEvent.click(screen.getByRole('button', { name: '2' }));
    expect(screen.getByText(/Showing/i)).toHaveTextContent('Showing 26–50 of 120 tables');
    expect(screen.getByText('TBL_030')).toBeVisible();

    // Wildcard search narrows catalog cleanly
    fireEvent.change(screen.getByPlaceholderText(/Search tables/i), { target: { value: 'CLAIMS.*11?' } });
    expect(screen.getByText('TBL_110')).toBeVisible();
    expect(screen.queryByText('TBL_030')).not.toBeInTheDocument();
  });

  it('renders Day-0 3-card onboarding when tables are empty and dismissible Post-Import Smart Strip when rules are empty', () => {
    const onOpenUploadDdl = vi.fn();
    const onOpenLiveDb = vi.fn();
    const onOpenZeroPii = vi.fn();
    const onOpenSmart = vi.fn();
    const onOpenAutoPii = vi.fn();

    const emptySchema: SchemaResponse = { ...SCHEMA, tables: [] };
    const noRulesConfig: ProjectConfig = { ...CONFIG, tables: {}, projectTables: [] };

    const { rerender } = render(
      <MantineProvider env="test">
        <DataSourcesView
          workspace="new-proj"
          schema={emptySchema}
          config={noRulesConfig}
          canEdit
          onRefresh={vi.fn().mockResolvedValue(undefined)}
          onOpenUploadDdl={onOpenUploadDdl}
          onOpenLiveDb={onOpenLiveDb}
          onOpenSmartRules={onOpenSmart}
          onOpenZeroPiiProfiler={onOpenZeroPii}
          onOpenAutoPii={onOpenAutoPii}
          onSelectTable={vi.fn()}
        />
      </MantineProvider>
    );

    const onboarding = screen.getByTestId('day0-onboarding');
    expect(onboarding).toBeVisible();
    fireEvent.click(within(onboarding).getByRole('button', { name: 'Upload DDL' }));
    fireEvent.click(within(onboarding).getByRole('button', { name: 'Introspect Live DB' }));
    fireEvent.click(within(onboarding).getByRole('button', { name: 'Zero-PII Profile' }));
    expect(onOpenUploadDdl).toHaveBeenCalledTimes(1);
    expect(onOpenLiveDb).toHaveBeenCalledTimes(1);
    expect(onOpenZeroPii).toHaveBeenCalledTimes(1);

    // Once tables load with 0 rules, show calm dismissible Post-Import Smart Strip
    rerender(
      <MantineProvider env="test">
        <DataSourcesView
          workspace="new-proj"
          schema={SCHEMA}
          config={noRulesConfig}
          canEdit
          onRefresh={vi.fn().mockResolvedValue(undefined)}
          onOpenUploadDdl={onOpenUploadDdl}
          onOpenLiveDb={onOpenLiveDb}
          onOpenSmartRules={onOpenSmart}
          onOpenZeroPiiProfiler={onOpenZeroPii}
          onOpenAutoPii={onOpenAutoPii}
          onSelectTable={vi.fn()}
        />
      </MantineProvider>
    );

    const strip = screen.getByTestId('post-import-strip');
    expect(strip).toBeVisible();
    fireEvent.click(within(strip).getByRole('button', { name: 'Auto-Configure Rules' }));
    fireEvent.click(within(strip).getByRole('button', { name: 'Auto-PII Scan' }));
    expect(onOpenSmart).toHaveBeenCalledTimes(1);
    expect(onOpenAutoPii).toHaveBeenCalledTimes(1);

    fireEvent.click(within(strip).getByRole('button', { name: 'Dismiss setup strip' }));
    expect(screen.queryByTestId('post-import-strip')).not.toBeInTheDocument();
  });
});
