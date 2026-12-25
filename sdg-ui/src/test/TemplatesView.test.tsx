import { useState } from 'react';
import { MantineProvider } from '@mantine/core';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { TemplatesView } from '../components/TemplatesView';
import type { ProjectConfig, SchemaResponse } from '../types';

const SCHEMA: SchemaResponse = {
  workspace: 'shop',
  dialect: 'POSTGRESQL',
  dataSources: [],
  tables: [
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
      primaryKeyColumns: ['ORDER_ID'],
      foreignKeys: [],
      checkConstraints: [],
    },
  ],
  plan: { insertOrder: [], deleteOrder: [], deferredCycleUpdates: [] },
  validationIssues: [],
  diff: null,
};

const INITIAL_CONFIG: ProjectConfig = {
  name: 'shop',
  dialect: 'POSTGRESQL',
  locale: 'en-US',
  seed: 42,
  defaultRows: 100,
  edgeCaseRate: 0.05,
  chunkCommitSize: 1000,
  ddlFiles: [],
  tables: {},
  invariants: [
    {
      name: 'Check card',
      type: 'PARENT_CHILD_CARDINALITY',
      table: 'CORE.CUSTOMERS',
      childTable: 'CORE.ORDERS',
      when: "#row['TIER']=='VIP'",
      minCount: 1,
      maxCount: 5,
    },
    {
      name: 'Check life',
      type: 'LIFECYCLE_ORDER',
      table: 'CORE.ORDERS',
      firstMatchExpression: "#row['STATUS']=='NEW'",
    },
    { name: 'Check split', type: 'SIBLING_SUM', table: 'CORE.ORDERS', sumColumn: 'AMT', expectedTotal: 100 },
    {
      name: 'Check sfk',
      type: 'SCOPED_FK',
      table: 'CORE.ORDERS',
      fkColumns: ['BANK_ID'],
      localColumn: 'ORG_ID',
      matchColumn: 'ORG_ID',
    },
    { name: 'Check sm', type: 'STATE_MACHINE', table: 'CORE.ORDERS', stateColumn: 'STATUS', initialState: 'NEW' },
    {
      name: 'Check nr',
      type: 'NON_OVERLAPPING_RANGE',
      table: 'CORE.ORDERS',
      startColumn: 'S',
      endColumn: 'E',
      maxConcurrent: 2,
      columns: ['ROOM_ID'],
    },
    { name: 'Check xor', type: 'EXCLUSIVE_GROUP', table: 'CORE.ORDERS', columns: ['A', 'B'] },
  ],
};

function Harness({
  initialConfig = INITIAL_CONFIG,
  canEdit = true,
  onSaveConfig = vi.fn().mockResolvedValue(undefined),
  onRevertConfig = vi.fn(),
  onOpenBusinessRules = vi.fn(),
}: {
  initialConfig?: ProjectConfig;
  canEdit?: boolean;
  onSaveConfig?: (c: ProjectConfig) => Promise<void>;
  onRevertConfig?: () => void;
  onOpenBusinessRules?: () => void;
}) {
  const [cfg, setCfg] = useState(initialConfig);
  const [dirty, setDirty] = useState(false);
  return (
    <MantineProvider env="test">
      <TemplatesView
        schema={SCHEMA}
        config={cfg}
        isDirty={dirty}
        canEdit={canEdit}
        onConfigChange={(next) => {
          setCfg(next);
          setDirty(true);
        }}
        onSaveConfig={onSaveConfig}
        onRevertConfig={onRevertConfig}
        onOpenBusinessRules={onOpenBusinessRules}
      />
    </MantineProvider>
  );
}

describe('TemplatesView', () => {
  it('adds all 6 template types, attaches wildcard column patterns, manages assertions & invariants, and saves', async () => {
    const onSave = vi.fn().mockResolvedValue(undefined);
    const onRevert = vi.fn();
    const onOpenRules = vi.fn();

    render(<Harness onSaveConfig={onSave} onRevertConfig={onRevert} onOpenBusinessRules={onOpenRules} />);

    const typesToAdd: [string, RegExp][] = [
      ['pat_tpl', /Pattern Mask/i],
      ['seq_tpl', /Formatted Sequence/i],
      ['reg_tpl', /Regular Expression/i],
      ['fak_tpl', /Faker \/ Enterprise/i],
      ['str_tpl', /Random String/i],
      ['rng_tpl', /Numeric Range/i],
    ];

    for (const [tplName, optRe] of typesToAdd) {
      fireEvent.click(screen.getByRole('button', { name: 'New Template' }));
      fireEvent.change(await screen.findByLabelText('Template Name'), { target: { value: tplName } });
      fireEvent.click(screen.getByRole('textbox', { name: 'Generator Type' }));
      fireEvent.click(screen.getByRole('option', { name: optRe }));
      fireEvent.click(screen.getByRole('button', { name: 'Add Template' }));
    }
    expect(screen.getByText('pat_tpl')).toBeVisible();
    expect(screen.getByText('rng_tpl')).toBeVisible();

    // Inline Bind popover attaches a wildcard pattern directly to pat_tpl row
    fireEvent.click(screen.getAllByRole('button', { name: 'Bind' })[0]);
    fireEvent.change(await screen.findByLabelText(/Column Name Pattern/i), { target: { value: '*_CARD' } });
    fireEvent.click(screen.getByRole('button', { name: 'Add Pattern' }));
    expect(screen.getByText('*_CARD')).toBeVisible();

    // Delete pat_tpl also removes its wildcard pattern
    fireEvent.click(screen.getByRole('button', { name: 'Delete template pat_tpl' }));
    expect(screen.queryByText('*_CARD')).not.toBeInTheDocument();

    // Add a quality assertion via narrow StudioDrawer
    fireEvent.click(screen.getByRole('button', { name: 'Add Assertion' }));
    fireEvent.change(await screen.findByLabelText('Assertion Name'), { target: { value: 'Orders check' } });
    fireEvent.click(screen.getByRole('textbox', { name: 'Table' }));
    fireEvent.click(screen.getByRole('option', { name: 'CORE.ORDERS' }));
    fireEvent.change(screen.getByLabelText('Min Rows'), { target: { value: '10' } });
    fireEvent.change(screen.getByLabelText('Max Rows'), { target: { value: '500' } });
    fireEvent.click(screen.getByRole('textbox', { name: /Column \(optional\)/i }));
    fireEvent.click(screen.getByRole('option', { name: 'CARD_NUM' }));
    fireEvent.change(screen.getByLabelText('Max Null %'), { target: { value: '20' } });
    fireEvent.change(screen.getByLabelText('Min Distinct'), { target: { value: '5' } });
    const addButtons = screen.getAllByRole('button', { name: 'Add Assertion' });
    fireEvent.click(addButtons[addButtons.length - 1]);
    expect(screen.getByText('Orders check')).toBeVisible();
    expect(screen.getByText(/minRows >= 10/)).toBeVisible();

    // Jump to Cross-Table Rules
    fireEvent.click(screen.getByRole('button', { name: /Manage in Cross-Table Rules/i }));
    expect(onOpenRules).toHaveBeenCalledTimes(1);

    // Save & Revert
    fireEvent.click(screen.getByRole('button', { name: 'Save Changes' }));
    await waitFor(() => expect(onSave).toHaveBeenCalledTimes(1));
    fireEvent.click(screen.getByRole('button', { name: 'Revert' }));
    expect(onRevert).toHaveBeenCalledTimes(1);
  });

  it('renders empty read-only view cleanly without edit actions', () => {
    render(<Harness initialConfig={{ ...INITIAL_CONFIG, invariants: [] }} canEdit={false} />);
    expect(screen.getByText(/No reusable column templates yet/i)).toBeVisible();
    expect(screen.getByText(/No quality-gate assertions configured/i)).toBeVisible();
    expect(screen.getByText(/Auto-attached from Cross-Table Rules/i)).toBeVisible();
    expect(screen.queryByRole('button', { name: 'Save Changes' })).not.toBeInTheDocument();
  });

  it('quick-adds starter templates and quality-gate assertions in one click', () => {
    render(<Harness initialConfig={{ ...INITIAL_CONFIG, invariants: [] }} canEdit={true} />);
    fireEvent.click(screen.getByRole('button', { name: 'Luhn Test Card' }));
    expect(screen.getAllByText('luhn_card')[0]).toBeVisible();
    expect(screen.getByText('*_CARD_NUM')).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: /Require rows on ORDERS/i }));
    expect(screen.getByText('Non-empty CORE.ORDERS')).toBeVisible();
  });
});
