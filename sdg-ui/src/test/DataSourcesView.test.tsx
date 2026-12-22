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

  it('adds/removes data sources, switches cards & list views, filters tables, and manages logical mappings', async () => {
    const addDsSpy = vi.spyOn(api, 'addDataSource').mockResolvedValue(SCHEMA);
    const removeDsSpy = vi.spyOn(api, 'removeDataSource').mockResolvedValue(SCHEMA);
    const addMapSpy = vi.spyOn(api, 'addMapping').mockResolvedValue(SCHEMA);
    const removeMapSpy = vi.spyOn(api, 'removeMapping').mockResolvedValue(SCHEMA);

    const onRefresh = vi.fn().mockResolvedValue(undefined);
    const onOpenUploadDdl = vi.fn();
    const onOpenLiveDb = vi.fn();
    const onOpenZeroPii = vi.fn();
    const onOpenAutoPii = vi.fn();
    const onOpenViewSynthesis = vi.fn();
    const onOpenScope = vi.fn();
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
          onOpenZeroPiiProfiler={onOpenZeroPii}
          onOpenAutoPii={onOpenAutoPii}
          onOpenViewSynthesis={onOpenViewSynthesis}
          onOpenScopeModal={onOpenScope}
          onSelectTable={onSelectTable}
        />
      </MantineProvider>
    );

    // Header actions & data source card buttons
    fireEvent.click(screen.getByRole('button', { name: /Zero-PII Profile/i }));
    fireEvent.click(screen.getByRole('button', { name: /Auto-PII Scan/i }));
    fireEvent.click(screen.getByRole('button', { name: /From SQL View/i }));
    fireEvent.click(screen.getByRole('button', { name: /Table Scope/i }));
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

    // Table explorer filters: switch scope to All, switch view to List, hover/click card, click rule badge
    fireEvent.click(screen.getByText('All (2)'));
    fireEvent.click(screen.getByText('Row Check (1)'));
    expect(onSelectTable).toHaveBeenCalledWith('ora::FIN.LEDGER', 'row-rules');

    fireEvent.click(screen.getByText('List'));
    fireEvent.click(screen.getAllByRole('button', { name: 'Rules' })[0]);
    expect(onSelectTable).toHaveBeenCalled();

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
});
