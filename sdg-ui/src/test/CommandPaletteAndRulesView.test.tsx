import { MantineProvider } from '@mantine/core';
import { fireEvent, render, screen } from '@testing-library/react';
import { useState } from 'react';
import { describe, expect, it, vi } from 'vitest';
import { CommandPaletteModal, fuzzyScore } from '../components/modals/CommandPaletteModal';
import { type RulesAndGatesTab, RulesAndGatesView } from '../components/RulesAndGatesView';
import type { ProjectConfig, SchemaResponse, TableDef, WorkspaceSummary } from '../types';

function makeCol(name: string, rawSqlType = 'VARCHAR(80)') {
  return {
    name,
    rawSqlType,
    logicalType: rawSqlType.startsWith('BIGINT') ? 'BIGINT' : 'VARCHAR',
    length: 80,
    precision: null,
    scale: null,
    nullable: true,
    defaultExpression: null,
    identity: false,
    computed: false,
    temporal: false,
  };
}

const TABLES: TableDef[] = [
  {
    id: { dataSource: null, schema: 'CORE', name: 'CUSTOMERS' },
    columns: [makeCol('CUSTOMER_ID', 'BIGINT'), makeCol('EMAIL_ADDRESS')],
    primaryKeyColumns: ['CUSTOMER_ID'],
    foreignKeys: [],
    checkConstraints: [],
  },
  {
    id: { dataSource: null, schema: 'CORE', name: 'ORDERS' },
    columns: [makeCol('ORDER_ID', 'BIGINT'), makeCol('TOTAL_AMOUNT', 'DECIMAL(12,2)')],
    primaryKeyColumns: ['ORDER_ID'],
    foreignKeys: [],
    checkConstraints: [],
  },
];

const WORKSPACES: WorkspaceSummary[] = [
  {
    name: 'alpha',
    dialect: 'POSTGRESQL',
    seed: 42,
    ddlFileCount: 1,
    tableCount: 2,
    dataSourceCount: 1,
    ddlFiles: ['schema.sql'],
    dataSources: [],
    sample: false,
  },
  {
    name: 'retail-demo',
    dialect: 'MYSQL',
    seed: 7,
    ddlFileCount: 1,
    tableCount: 4,
    dataSourceCount: 1,
    ddlFiles: ['retail.sql'],
    dataSources: [],
    sample: true,
  },
];

const SCHEMA: SchemaResponse = {
  workspace: 'alpha',
  dialect: 'POSTGRESQL',
  dataSources: [],
  tables: TABLES,
  plan: { insertOrder: [], deleteOrder: [], deferredCycleUpdates: [] },
  validationIssues: [],
  diff: null,
};

const CONFIG: ProjectConfig = {
  name: 'alpha',
  dialect: 'POSTGRESQL',
  locale: 'en-US',
  seed: 42,
  defaultRows: 100,
  edgeCaseRate: 0.05,
  chunkCommitSize: 1000,
  ddlFiles: [],
  templates: { email_tpl: { type: 'FAKER', expression: 'internet.emailAddress' } },
  tables: {
    'CORE.ORDERS': {
      mode: 'GENERATE',
      columns: {},
      rowInvariants: [{ expression: 'TOTAL_AMOUNT > 0' }],
    },
  },
  invariants: [
    {
      name: 'Order total positive',
      type: 'LIFECYCLE_ORDER',
      table: 'CORE.ORDERS',
      firstMatchExpression: "#row['TOTAL_AMOUNT'] > 0",
    },
  ],
};

function PaletteHarness({
  onSelectTable = vi.fn(),
  onSelectColumn = vi.fn(),
  onSwitchProject = vi.fn(),
  onRunToggleTheme = vi.fn(),
  onCompileRule = vi.fn(),
  onClose = vi.fn(),
}: {
  onSelectTable?: (fq: string) => void;
  onSelectColumn?: (fq: string, col: string) => void;
  onSwitchProject?: (name: string) => void;
  onRunToggleTheme?: () => void;
  onCompileRule?: (prompt: string) => void;
  onClose?: () => void;
}) {
  const [query, setQuery] = useState('');
  return (
    <MantineProvider env="test">
      <CommandPaletteModal
        opened
        query={query}
        activeWs="alpha"
        tables={TABLES}
        workspaces={WORKSPACES}
        actions={[
          { label: 'Auto-Configure Smart Rules', group: 'Action', run: vi.fn() },
          { label: 'Toggle Theme (Light / Dark)', group: 'Action', keywords: 'appearance', run: onRunToggleTheme },
        ]}
        onQueryChange={setQuery}
        onClose={onClose}
        onSelectTable={onSelectTable}
        onSelectColumn={onSelectColumn}
        onSwitchProject={onSwitchProject}
        onCompileRule={onCompileRule}
      />
    </MantineProvider>
  );
}

describe('CommandPaletteModal keyboard navigation & fuzzy indexing', () => {
  it('scores exact, prefix, substring, and subsequence fuzzy matches accurately', () => {
    expect(fuzzyScore('CUSTOMERS.EMAIL_ADDRESS', 'customers.email')).toBeGreaterThan(70);
    expect(fuzzyScore('CUSTOMERS.EMAIL_ADDRESS', 'cstema')).toBeGreaterThan(0);
    expect(fuzzyScore('ORDERS', 'zzzz')).toBe(0);
  });

  it('supports ArrowDown, ArrowUp, Enter, and aria-activedescendant across tables and actions', () => {
    const onSelectTable = vi.fn();
    const onClose = vi.fn();

    render(<PaletteHarness onSelectTable={onSelectTable} onClose={onClose} />);

    const input = screen.getByRole('combobox', { name: /Search tables, columns, views, or actions/i });
    const options = screen.getAllByRole('option');
    expect(options.length).toBeGreaterThan(2);

    // Initial selection is option 0 (CUSTOMERS)
    expect(input).toHaveAttribute('aria-activedescendant', options[0].id);
    expect(options[0]).toHaveAttribute('aria-selected', 'true');

    // ArrowDown moves to option 1 (ORDERS)
    fireEvent.keyDown(input, { key: 'ArrowDown' });
    expect(input).toHaveAttribute('aria-activedescendant', options[1].id);
    expect(options[1]).toHaveAttribute('aria-selected', 'true');

    // ArrowUp returns to option 0, ArrowDown goes back to option 1, Enter selects ORDERS
    fireEvent.keyDown(input, { key: 'ArrowUp' });
    expect(input).toHaveAttribute('aria-activedescendant', options[0].id);
    fireEvent.keyDown(input, { key: 'ArrowDown' });
    fireEvent.keyDown(input, { key: 'Enter' });

    expect(onClose).toHaveBeenCalledTimes(1);
    expect(onSelectTable).toHaveBeenCalledWith('CORE.ORDERS');
  });

  it('fuzzy-indexes table.column and jumps directly to that column via Enter', () => {
    const onSelectColumn = vi.fn();
    const onClose = vi.fn();

    render(<PaletteHarness onSelectColumn={onSelectColumn} onClose={onClose} />);

    const input = screen.getByRole('combobox');
    fireEvent.change(input, { target: { value: 'customers.email' } });

    expect(screen.getByText('CUSTOMERS.EMAIL_ADDRESS')).toBeVisible();
    fireEvent.keyDown(input, { key: 'Enter' });

    expect(onClose).toHaveBeenCalledTimes(1);
    expect(onSelectColumn).toHaveBeenCalledWith('CORE.CUSTOMERS', 'EMAIL_ADDRESS');
  });

  it('executes Toggle Theme action via fuzzy keyword search and Enter', () => {
    const onRunToggleTheme = vi.fn();
    render(<PaletteHarness onRunToggleTheme={onRunToggleTheme} />);

    const input = screen.getByRole('combobox');
    fireEvent.change(input, { target: { value: 'appearance' } });
    fireEvent.keyDown(input, { key: 'Enter' });

    expect(onRunToggleTheme).toHaveBeenCalledTimes(1);
  });

  it('routes /rule <prompt> input to NL-to-YAML rule compilation', () => {
    const onCompileRule = vi.fn();
    const onClose = vi.fn();
    render(<PaletteHarness onCompileRule={onCompileRule} onClose={onClose} />);

    const input = screen.getByRole('combobox');
    fireEvent.change(input, { target: { value: '/rule ' } });
    expect(screen.getByText(/Type a rule description after \/rule/i)).toBeVisible();

    fireEvent.change(input, { target: { value: '/rule orders.total_amount >= 10' } });
    expect(screen.getByText(/Compile rule: "orders\.total_amount >= 10"/i)).toBeVisible();
    fireEvent.keyDown(input, { key: 'Enter' });

    expect(onClose).toHaveBeenCalledTimes(1);
    expect(onCompileRule).toHaveBeenCalledWith('orders.total_amount >= 10');
  });
});

describe('RulesAndGatesView', () => {
  it('switches across Cross-Table Rules, Column Templates, and Quality Gates underline tabs', () => {
    function Harness() {
      const [tab, setTab] = useState<RulesAndGatesTab>('rules');
      return (
        <MantineProvider env="test">
          <RulesAndGatesView
            workspace="alpha"
            schema={SCHEMA}
            config={CONFIG}
            isDirty={false}
            canEdit
            activeTab={tab}
            onTabChange={setTab}
            onConfigChange={vi.fn()}
            onSaveConfig={vi.fn().mockResolvedValue(undefined)}
            onRevertConfig={vi.fn()}
            onJumpToTable={vi.fn()}
          />
        </MantineProvider>
      );
    }

    render(<Harness />);

    expect(screen.getByRole('tab', { name: /Cross-Table Rules/i })).toHaveAttribute('aria-selected', 'true');
    expect(screen.getByRole('heading', { name: 'Cross-Table Rules & Lifecycles' })).toBeVisible();

    fireEvent.click(screen.getByRole('tab', { name: /Column Templates/i }));
    expect(screen.getByRole('tab', { name: /Column Templates/i })).toHaveAttribute('aria-selected', 'true');
    expect(screen.getByRole('heading', { name: 'Reusable Column Templates' })).toBeVisible();

    fireEvent.click(screen.getByRole('tab', { name: /Quality Gates/i }));
    expect(screen.getByRole('tab', { name: /Quality Gates/i })).toHaveAttribute('aria-selected', 'true');
    expect(screen.getByRole('heading', { name: 'Quality-Gate Assertions' })).toBeVisible();

    // Clicking "Manage in Cross-Table Rules" inside QualityGatesSection returns to Cross-Table Rules tab
    fireEvent.click(screen.getByRole('button', { name: /Manage in Cross-Table Rules/i }));
    expect(screen.getByRole('tab', { name: /Cross-Table Rules/i })).toHaveAttribute('aria-selected', 'true');
  });
});
