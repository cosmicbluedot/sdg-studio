import { MantineProvider } from '@mantine/core';
import { render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { ColumnInspectorPanel, type ColumnInspectorPanelProps } from '../components/tables/ColumnInspectorPanel';
import type { ColumnDef, PreviewResponse, TableConfig, TableDef } from '../types';

const ORDER_ID_COL: ColumnDef = {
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
};

const STATUS_CODE_COL: ColumnDef = {
  name: 'STATUS_CODE',
  rawSqlType: 'VARCHAR',
  logicalType: 'VARCHAR',
  length: 16,
  precision: null,
  scale: null,
  nullable: true,
  defaultExpression: null,
  identity: false,
  computed: false,
  temporal: false,
};

const ORDERS_TABLE: TableDef = {
  id: { dataSource: null, schema: 'CORE', name: 'ORDERS' },
  columns: [ORDER_ID_COL, STATUS_CODE_COL],
  primaryKeyColumns: ['ORDER_ID'],
  foreignKeys: [],
  checkConstraints: [],
};

const SAMPLE_PREVIEW: PreviewResponse = {
  table: 'CORE.ORDERS',
  columns: ['ORDER_ID', 'STATUS_CODE'],
  rows: [
    { ORDER_ID: 101, STATUS_CODE: 'OPEN' },
    { ORDER_ID: 102, STATUS_CODE: 'APPROVED' },
    { ORDER_ID: 103, STATUS_CODE: 'CLOSED' },
    { ORDER_ID: 104, STATUS_CODE: null },
  ],
};

const BASE_TABLE_CFG: TableConfig = {
  mode: 'GENERATE',
  columns: {
    STATUS_CODE: { type: 'AUTO' },
  },
  logicalUniqueKeys: [
    {
      name: 'Unique order status',
      columns: ['ORDER_ID', 'STATUS_CODE'],
    },
  ],
  rowInvariants: [
    {
      name: 'Disallow invalid status',
      expression: "#row['STATUS_CODE'] != 'INVALID'",
    },
  ],
};

function renderInspector(overrides: Partial<ColumnInspectorPanelProps> = {}) {
  const callbacks = {
    onRefreshPreview: vi.fn(),
    onUpdateColumnRule: vi.fn(),
    onResetColumnRule: vi.fn(),
    onUpdateTableConfig: vi.fn(),
    onAddColumnCheck: vi.fn(),
    onClose: vi.fn(),
  };

  render(
    <MantineProvider env="test">
      <ColumnInspectorPanel
        editingCol={STATUS_CODE_COL}
        editingRule={{ type: 'AUTO' }}
        isWideStudio
        isColumnsTab
        table={ORDERS_TABLE}
        tableKey="CORE.ORDERS"
        tableCfg={BASE_TABLE_CFG}
        canEdit
        templateNames={[]}
        preview={SAMPLE_PREVIEW}
        previewLoading={false}
        validationIssues={[]}
        {...callbacks}
        {...overrides}
      />
    </MantineProvider>
  );

  return callbacks;
}

describe('ColumnInspectorPanel', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('renders desktop docked inspector with header, live sample chips, and pinned footer callbacks', async () => {
    const user = userEvent.setup();
    const { onRefreshPreview, onResetColumnRule, onClose } = renderInspector();

    const aside = screen.getByRole('complementary', { name: 'Column inspector for STATUS_CODE' });
    expect(aside).toHaveClass('sdg-studio-inspector');

    const header = aside.querySelector('.sdg-studio-inspector-header');
    expect(header).not.toBeNull();
    expect(within(header as HTMLElement).getByText('STATUS_CODE')).toBeInTheDocument();
    expect(within(header as HTMLElement).getByText('VARCHAR(16)')).toBeInTheDocument();

    expect(screen.getByText('Before → After')).toBeInTheDocument();
    expect(screen.getByText('OPEN')).toBeInTheDocument();
    expect(screen.getByText('APPROVED')).toBeInTheDocument();
    expect(screen.getByText('CLOSED')).toBeInTheDocument();
    expect(screen.getByText('NULL')).toBeInTheDocument();
    expect(screen.getByText('No Duplicates')).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Refresh sample values' }));
    expect(onRefreshPreview).toHaveBeenCalledTimes(1);

    const footer = aside.querySelector('.sdg-studio-inspector-footer');
    expect(footer).not.toBeNull();
    const footerScope = within(footer as HTMLElement);

    await user.click(footerScope.getByRole('button', { name: 'Reset to Auto' }));
    expect(onResetColumnRule).toHaveBeenCalledTimes(1);
    expect(onResetColumnRule).toHaveBeenCalledWith('STATUS_CODE');
    expect(onClose).not.toHaveBeenCalled();

    await user.click(footerScope.getByRole('button', { name: 'Done' }));
    expect(onClose).toHaveBeenCalledTimes(1);
  });

  it('adds an extra column check via callback and removes an existing matching check', async () => {
    const user = userEvent.setup();
    const { onAddColumnCheck, onUpdateTableConfig } = renderInspector();

    const addCheckButton = screen.getByRole('button', { name: 'Add Check' });
    expect(addCheckButton).toBeDisabled();

    await user.type(screen.getByLabelText('Check Name (optional)'), 'Status must be settled');
    await user.type(screen.getByPlaceholderText('e.g. 0 or 20200101'), 'SETTLED');

    expect(addCheckButton).toBeEnabled();
    await user.click(addCheckButton);

    expect(onAddColumnCheck).toHaveBeenCalledTimes(1);
    expect(onAddColumnCheck).toHaveBeenCalledWith('Status must be settled', "#row['STATUS_CODE'] == 'SETTLED'");
    expect(addCheckButton).toBeDisabled();

    expect(screen.getByText('Disallow invalid status')).toBeInTheDocument();
    expect(screen.getByText('STATUS_CODE != INVALID')).toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Remove check' }));
    expect(onUpdateTableConfig).toHaveBeenCalledTimes(1);
    expect(onUpdateTableConfig).toHaveBeenCalledWith({ rowInvariants: [] });
  });

  it('renders Before -> After micro-diff values, latency badge, and column violations', () => {
    renderInspector({
      preview: null,
      microPreview: {
        focusTable: 'CORE.ORDERS',
        seed: 42,
        durationMs: 18,
        columns: ['ORDER_ID', 'STATUS_CODE'],
        columnHighlights: [],
        beforeRows: [{ ORDER_ID: 1, STATUS_CODE: 'OPEN' }],
        afterRows: [{ ORDER_ID: 1, STATUS_CODE: 'SETTLED' }],
        changedColumns: ['STATUS_CODE'],
        violations: [
          {
            table: 'CORE.ORDERS',
            rowIndex: 0,
            column: 'STATUS_CODE',
            ruleId: 'Disallow invalid status',
            ruleKind: 'ROW_INVARIANT',
            message: 'Status must be active',
          },
        ],
        assertions: [],
        warnings: [],
      },
    });

    expect(screen.getByText('Before → After')).toBeInTheDocument();
    expect(screen.getByText('18 ms')).toBeInTheDocument();
    expect(screen.getByText('OPEN')).toBeInTheDocument();
    expect(screen.getByText('SETTLED')).toBeInTheDocument();
    expect(screen.getByText(/Row #1 \(ROW_INVARIANT\): Status must be active/i)).toBeInTheDocument();
  });
});
