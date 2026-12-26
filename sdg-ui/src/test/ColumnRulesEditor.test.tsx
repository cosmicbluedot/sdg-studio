import { MantineProvider } from '@mantine/core';
import { render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api';
import { ColumnRulesEditor } from '../components/ColumnRulesEditor';
import type { ProjectConfig, TableDef } from '../types';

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
      name: 'CUSTOMER_ID',
      rawSqlType: 'BIGINT',
      logicalType: 'BIGINT',
      length: null,
      precision: 19,
      scale: 0,
      nullable: false,
      defaultExpression: null,
      identity: false,
      computed: false,
      temporal: false,
    },
    {
      name: 'CUSTOMER_EMAIL',
      rawSqlType: 'VARCHAR',
      logicalType: 'VARCHAR',
      length: 120,
      precision: null,
      scale: null,
      nullable: true,
      defaultExpression: null,
      identity: false,
      computed: false,
      temporal: false,
    },
    {
      name: 'ORDER_TOTAL',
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
  primaryKeyColumns: ['ORDER_ID'],
  foreignKeys: [
    {
      name: 'FK_ORDERS_CUSTOMER',
      sourceTable: { dataSource: null, schema: 'CORE', name: 'ORDERS' },
      sourceColumns: ['CUSTOMER_ID'],
      targetTable: { dataSource: null, schema: 'CORE', name: 'CUSTOMERS' },
      targetColumns: ['CUSTOMER_ID'],
      logical: false,
    },
  ],
  checkConstraints: [],
};

const BASE_CONFIG: ProjectConfig = {
  name: 'shop-demo',
  dialect: 'POSTGRESQL',
  seed: 42,
  defaultRows: 100,
  edgeCaseRate: 0.05,
  chunkCommitSize: 1000,
  ddlFiles: ['schema.sql'],
  tables: {
    'CORE.ORDERS': {
      mode: 'GENERATE',
      columns: {
        ORDER_TOTAL: { type: 'RANGE', min: 10, max: 500 },
      },
    },
  },
};

function renderEditor(options: { isDirty?: boolean; canEdit?: boolean; config?: ProjectConfig } = {}) {
  const callbacks = {
    onConfigChange: vi.fn(),
    onSaveConfig: vi.fn<(updated: ProjectConfig) => Promise<void>>().mockResolvedValue(undefined),
    onRevertConfig: vi.fn(),
    onJumpToTable: vi.fn(),
  };

  render(
    <MantineProvider env="test">
      <ColumnRulesEditor
        workspace="shop-demo"
        table={ORDERS_TABLE}
        allTables={[ORDERS_TABLE]}
        config={options.config ?? BASE_CONFIG}
        isDirty={options.isDirty ?? false}
        canEdit={options.canEdit ?? true}
        {...callbacks}
      />
    </MantineProvider>
  );

  return callbacks;
}

describe('ColumnRulesEditor (Table Studio)', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('filters columns by search query and segmented category tabs', async () => {
    const user = userEvent.setup();
    renderEditor();

    const table = screen.getByRole('table');
    expect(within(table).getByText('ORDER_ID')).toBeVisible();
    expect(within(table).getByText('CUSTOMER_ID')).toBeVisible();
    expect(within(table).getByText('CUSTOMER_EMAIL')).toBeVisible();
    expect(within(table).getByText('ORDER_TOTAL')).toBeVisible();

    // Filter to Custom Rules only -> shows ORDER_TOTAL, hides unconfigured columns
    await user.click(screen.getByText('Custom Rules'));
    expect(within(table).getByText('ORDER_TOTAL')).toBeVisible();
    expect(within(table).queryByText('CUSTOMER_EMAIL')).not.toBeInTheDocument();

    // Filter to PK / FK -> shows ORDER_ID and CUSTOMER_ID
    await user.click(screen.getByText('PK / FK'));
    expect(within(table).getByText('ORDER_ID')).toBeVisible();
    expect(within(table).getByText('CUSTOMER_ID')).toBeVisible();
    expect(within(table).queryByText('ORDER_TOTAL')).not.toBeInTheDocument();

    // Back to All + search by text
    await user.click(screen.getByText('All (4)'));
    await user.type(screen.getByPlaceholderText('Filter columns by name or type...'), 'EMAIL');
    expect(within(table).getByText('CUSTOMER_EMAIL')).toBeVisible();
    expect(within(table).queryByText('ORDER_TOTAL')).not.toBeInTheDocument();
  });

  it('opens column inspector on click, triggers microPreview, resets a custom column rule, and handles Save/Revert when dirty', async () => {
    const user = userEvent.setup();
    vi.spyOn(api, 'microPreview').mockResolvedValue({
      focusTable: 'CORE.ORDERS',
      seed: 42,
      durationMs: 14,
      columns: ['ORDER_ID', 'ORDER_TOTAL'],
      columnHighlights: [],
      beforeRows: [{ ORDER_ID: 1, ORDER_TOTAL: 42.5 }],
      afterRows: [{ ORDER_ID: 1, ORDER_TOTAL: 99.5 }],
      changedColumns: ['ORDER_TOTAL'],
      violations: [],
      assertions: [],
      warnings: [],
    });

    const { onConfigChange, onSaveConfig, onRevertConfig } = renderEditor({ isDirty: true });

    const table = screen.getByRole('table');
    // Click ORDER_TOTAL row to open inspector drawer (narrow viewport in jsdom matchMedia)
    await user.click(within(table).getByText('ORDER_TOTAL'));
    const dialog = await screen.findByRole('dialog');
    expect(dialog).toBeVisible();
    expect(within(dialog).getByText('Before → After')).toBeVisible();

    // Reset to Auto emits config with ORDER_TOTAL removed from columns
    await user.click(within(dialog).getByRole('button', { name: 'Reset to Auto' }));
    expect(onConfigChange).toHaveBeenCalledTimes(1);
    const nextCfg = onConfigChange.mock.calls[0][0] as ProjectConfig;
    expect(nextCfg.tables['CORE.ORDERS'].columns?.ORDER_TOTAL).toBeUndefined();

    // Close drawer, then trigger Save & Revert actions in Table Studio header
    await user.click(within(dialog).getByRole('button', { name: 'Done' }));
    await user.click(screen.getByRole('button', { name: /^Save/i }));
    expect(onSaveConfig).toHaveBeenCalledTimes(1);

    await user.click(screen.getByRole('button', { name: /Revert/i }));
    expect(onRevertConfig).toHaveBeenCalledTimes(1);
  });

  it('marks foreign-key columns as Managed and disables editing in read-only mode', () => {
    renderEditor({ canEdit: false });

    const table = screen.getByRole('table');
    const fkRow = within(table).getByText('CUSTOMER_ID').closest('tr');
    expect(fkRow).not.toBeNull();
    expect(within(fkRow as HTMLElement).getByText('Managed')).toBeVisible();

    // No Save button shown when canEdit is false
    expect(screen.queryByRole('button', { name: /^Save/i })).not.toBeInTheDocument();
  });

  it('omits retired SamplePreviewCard/Preview button, reveals progressive capability tabs, and switches table mode', async () => {
    const user = userEvent.setup();
    const { onConfigChange } = renderEditor();

    expect(screen.queryByRole('button', { name: /Preview Sample Rows/i })).not.toBeInTheDocument();

    // Progressive + Capability menu reveals Lookups tab
    expect(screen.queryByRole('tab', { name: /Lookups/i })).not.toBeInTheDocument();
    await user.click(screen.getByRole('button', { name: /Capability/i }));
    await user.click(await screen.findByRole('menuitem', { name: 'Lookups' }));
    expect(screen.getByRole('tab', { name: /Lookups/i })).toBeVisible();

    const perParent = screen.queryByText(/Per parent/i);
    if (perParent) {
      await user.click(perParent);
    }

    await user.click(screen.getByRole('textbox', { name: 'How should SDG populate this table?' }));
    await user.click(await screen.findByRole('option', { name: /Use existing rows from live DB/i }));
    expect(onConfigChange).toHaveBeenCalled();
    const lastCfg = onConfigChange.mock.calls[onConfigChange.mock.calls.length - 1][0] as ProjectConfig;
    expect(lastCfg.tables['CORE.ORDERS'].mode).toBe('EXISTING_DB');
  });
});
