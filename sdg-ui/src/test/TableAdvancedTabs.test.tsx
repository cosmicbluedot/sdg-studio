import { MantineProvider, Tabs } from '@mantine/core';
import { render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { useState } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api';
import {
  TableAdvancedTabPanels,
  TableAdvancedTabTriggers,
  type TableCapabilityKey,
} from '../components/tables/TableAdvancedTabs';
import type { TableConfig, TableDef } from '../types';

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
    {
      name: 'FIRST_NAME',
      rawSqlType: 'VARCHAR',
      logicalType: 'VARCHAR',
      length: 60,
      precision: null,
      scale: null,
      nullable: false,
      defaultExpression: null,
      identity: false,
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
      name: 'TOTAL_AMOUNT',
      rawSqlType: 'DECIMAL',
      logicalType: 'DECIMAL',
      length: null,
      precision: 12,
      scale: 2,
      nullable: false,
      defaultExpression: null,
      identity: false,
      computed: false,
      temporal: false,
    },
    {
      name: 'EFF_FROM',
      rawSqlType: 'DATE',
      logicalType: 'DATE',
      length: null,
      precision: null,
      scale: null,
      nullable: false,
      defaultExpression: null,
      identity: false,
      computed: false,
      temporal: false,
    },
    {
      name: 'EFF_TO',
      rawSqlType: 'DATE',
      logicalType: 'DATE',
      length: null,
      precision: null,
      scale: null,
      nullable: false,
      defaultExpression: null,
      identity: false,
      computed: false,
      temporal: false,
    },
    {
      name: 'TIER',
      rawSqlType: 'VARCHAR',
      logicalType: 'VARCHAR',
      length: 20,
      precision: null,
      scale: null,
      nullable: false,
      defaultExpression: null,
      identity: false,
      computed: false,
      temporal: false,
    },
  ],
  primaryKeyColumns: ['ORDER_ID'],
  foreignKeys: [],
  checkConstraints: [],
};

const ORDER_ITEMS_TABLE: TableDef = {
  id: { dataSource: null, schema: 'CORE', name: 'ORDER_ITEMS' },
  columns: [
    {
      name: 'ITEM_ID',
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
      name: 'LINE_TOTAL',
      rawSqlType: 'DECIMAL',
      logicalType: 'DECIMAL',
      length: null,
      precision: 12,
      scale: 2,
      nullable: false,
      defaultExpression: null,
      identity: false,
      computed: false,
      temporal: false,
    },
  ],
  primaryKeyColumns: ['ITEM_ID'],
  foreignKeys: [],
  checkConstraints: [],
};

const ALL_COL_NAMES = ORDERS_TABLE.columns.map((c) => c.name);

function Harness({
  initialCfg = { mode: 'GENERATE', columns: {} },
  childTables = [ORDER_ITEMS_TABLE],
  canEdit = true,
  onPatchSpy,
}: {
  initialCfg?: TableConfig;
  childTables?: TableDef[];
  canEdit?: boolean;
  onPatchSpy?: (patch: Partial<TableConfig>) => void;
}) {
  const [tab, setTab] = useState<string>('groups');
  const [cfg, setCfg] = useState<TableConfig>(initialCfg);
  const [revealed, setRevealed] = useState<Set<TableCapabilityKey>>(() => new Set(['groups']));

  const revealAndSelect = (next: TableCapabilityKey) => {
    setRevealed((prev) => new Set(prev).add(next));
    setTab(next);
  };

  return (
    <MantineProvider env="test">
      <Tabs value={tab} onChange={(v) => setTab(v ?? 'groups')}>
        <Tabs.List>
          <TableAdvancedTabTriggers
            tableCfg={cfg}
            activeTab={tab}
            revealedTabs={revealed}
            onRevealAndSelectTab={revealAndSelect}
          />
        </Tabs.List>
        <TableAdvancedTabPanels
          workspace="shop"
          table={ORDERS_TABLE}
          tableKey="CORE.ORDERS"
          tableCfg={cfg}
          allColNames={ALL_COL_NAMES}
          childTables={childTables}
          canEdit={canEdit}
          onUpdateTableConfig={(patch) => {
            onPatchSpy?.(patch);
            setCfg((prev) => ({ ...prev, ...patch }));
          }}
          onSwitchToLookups={() => revealAndSelect('lookups')}
        />
      </Tabs>
    </MantineProvider>
  );
}

async function openCapabilityTab(user: ReturnType<typeof userEvent.setup>, menuLabel: string) {
  const existing = screen.queryByRole('tab', { name: new RegExp(menuLabel, 'i') });
  if (existing) {
    await user.click(existing);
    return;
  }
  await user.click(screen.getByRole('button', { name: /Capability/i }));
  await user.click(await screen.findByRole('menuitem', { name: menuLabel }));
}

async function pickSelectOption(user: ReturnType<typeof userEvent.setup>, label: string, optionName: string) {
  const input = screen.getByRole('textbox', { name: label });
  await user.click(input);
  const listbox = screen.getByRole('listbox', { name: label });
  await user.click(within(listbox).getByRole('option', { name: optionName }));
}

describe('TableAdvancedTabs', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('adds and removes correlated presets and switches to Lookups tab', async () => {
    const user = userEvent.setup();
    const onPatch = vi.fn();
    render(<Harness onPatchSpy={onPatch} />);

    // Pick First Name + Email and add PERSON_EMAIL preset
    await pickSelectOption(user, 'First Name', 'FIRST_NAME');
    await pickSelectOption(user, 'Email', 'EMAIL');
    await user.click(screen.getByRole('button', { name: 'Add Preset' }));

    expect(await screen.findByText(/firstName → FIRST_NAME · email → EMAIL/)).toBeVisible();
    expect(screen.getByRole('tab', { name: 'Presets (1)' })).toBeVisible();

    // Remove the preset
    await user.click(screen.getByRole('button', { name: 'Remove preset' }));
    expect(screen.queryByText(/firstName → FIRST_NAME · email → EMAIL/)).not.toBeInTheDocument();
    expect(screen.getByRole('tab', { name: 'Presets (0)' })).toBeVisible();

    // Switch to Lookups via shortcut button
    await user.click(screen.getByRole('button', { name: /Use Custom Lookup CSVs/i }));
    expect(screen.getByLabelText('Lookup CSV File')).toBeVisible();
  });

  it('adds a LOCALE_IDENTITY 40-country correlated preset', async () => {
    const user = userEvent.setup();
    render(<Harness />);

    await pickSelectOption(user, 'Built-in Preset', 'Locale Identity (40 Countries)');
    await pickSelectOption(user, 'Country', 'TIER');
    await pickSelectOption(user, 'Currency', 'EMAIL');
    await user.click(screen.getByRole('button', { name: 'Add Preset' }));

    expect(await screen.findByText(/country → TIER · currency → EMAIL/)).toBeVisible();
    expect(screen.getAllByText('LOCALE_IDENTITY').length).toBeGreaterThanOrEqual(2);
  });

  it('uploads a lookup CSV, maps columns, saves, and removes a lookup group', async () => {
    const user = userEvent.setup();
    vi.spyOn(api, 'uploadSeedFile').mockResolvedValue({
      seedFile: 'stores.csv',
      headers: ['StoreTier', 'Weight'],
    });
    render(<Harness />);

    await openCapabilityTab(user, 'Lookups');
    await user.type(screen.getByLabelText('Lookup CSV File'), 'stores.csv');

    await pickSelectOption(user, 'DB Table Column', 'TIER');
    await user.type(screen.getByLabelText('CSV Header (from file)'), 'StoreTier');
    await user.click(screen.getByRole('button', { name: 'Map Column' }));

    expect(screen.getByText('TIER ← StoreTier')).toBeVisible();

    await user.click(screen.getByRole('button', { name: 'Save Lookup Group' }));
    expect(await screen.findByText('stores.csv')).toBeVisible();

    await user.click(screen.getByRole('button', { name: 'Remove lookup CSV group' }));
    expect(screen.queryByText('stores.csv')).not.toBeInTheDocument();
  });

  it('enables and edits SCD Type 2 configuration', async () => {
    const user = userEvent.setup();
    const onPatch = vi.fn();
    render(<Harness onPatchSpy={onPatch} />);

    await openCapabilityTab(user, 'SCD Type 2');
    const toggle = screen.getByLabelText('Enable SCD Type 2');
    await user.click(toggle);

    expect(onPatch).toHaveBeenCalledWith(
      expect.objectContaining({
        scd2: expect.objectContaining({
          effectiveDateColumn: 'EFF_FROM',
          expirationDateColumn: 'EFF_TO',
          openEndDate: '9999-12-31',
        }),
      })
    );

    const openEnd = await screen.findByLabelText('Open End Date');
    await user.clear(openEnd);
    await user.type(openEnd, '2099-12-31');
    expect(screen.getByRole('tab', { name: /SCD Type 2 · On/i })).toBeVisible();

    // Disable SCD2
    await user.click(toggle);
    await waitFor(() => expect(screen.queryByLabelText('Open End Date')).not.toBeInTheDocument());
  });

  it('adds and removes a parent rollup and a QA scenario', async () => {
    const user = userEvent.setup();
    render(<Harness />);

    // Rollups tab
    await openCapabilityTab(user, 'Rollups');
    await user.click(screen.getByRole('button', { name: 'Add Parent Rollup' }));

    await pickSelectOption(user, 'Parent Column', 'TOTAL_AMOUNT');
    await pickSelectOption(user, 'Child Table', 'CORE.ORDER_ITEMS');
    await pickSelectOption(user, 'Child Column', 'LINE_TOTAL');
    const whereInput = screen.getByLabelText(/Optional WHERE/i);
    await user.click(whereInput);
    await user.paste("#row['LINE_TOTAL'] > 0");
    await user.click(screen.getByRole('button', { name: 'Add Rollup' }));

    expect(
      await screen.findByText(/TOTAL_AMOUNT = SUM\(CORE\.ORDER_ITEMS\.LINE_TOTAL\) WHERE #row\['LINE_TOTAL'\] > 0/)
    ).toBeVisible();

    // Scenarios tab
    await openCapabilityTab(user, 'Scenarios');
    await user.click(screen.getByRole('button', { name: 'Add QA Scenario' }));

    await user.type(screen.getByLabelText('Scenario Name'), 'vip_orders');
    await pickSelectOption(user, 'Override Column', 'TIER');
    await user.type(screen.getByLabelText('Fixed Value'), 'PLATINUM');
    await user.click(screen.getByRole('button', { name: 'Add Scenario' }));

    expect(await screen.findByText('vip_orders')).toBeVisible();
    expect(screen.getByText('TIER=PLATINUM')).toBeVisible();
  });

  it('renders read-only empty messages cleanly when canEdit is false', async () => {
    const user = userEvent.setup();
    render(<Harness canEdit={false} childTables={[]} />);

    expect(screen.getByText(/No built-in presets configured/i)).toBeVisible();
    await openCapabilityTab(user, 'Lookups');
    expect(screen.getByText(/No custom lookup CSVs configured/i)).toBeVisible();
    await openCapabilityTab(user, 'Rollups');
    expect(screen.getByText(/No parent rollups configured/i)).toBeVisible();
    await openCapabilityTab(user, 'Scenarios');
    expect(screen.getByText(/No QA scenarios configured/i)).toBeVisible();
  });

  it('hides empty capability tabs behind + Capability menu and surfaces populated tabs automatically', () => {
    render(
      <MantineProvider env="test">
        <Tabs value="groups">
          <Tabs.List>
            <TableAdvancedTabTriggers
              tableCfg={{
                mode: 'GENERATE',
                columns: {},
                lookupGroups: [{ csvFile: 'tiers.csv', columnMapping: { TIER: 'tier' } }],
              }}
            />
          </Tabs.List>
        </Tabs>
      </MantineProvider>
    );

    expect(screen.getByRole('tab', { name: 'Lookups (1)' })).toBeVisible();
    expect(screen.queryByRole('tab', { name: /Rollups/i })).not.toBeInTheDocument();
    expect(screen.getByRole('button', { name: /Capability/i })).toBeVisible();
  });
});
