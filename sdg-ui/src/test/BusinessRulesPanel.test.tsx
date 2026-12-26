import { MantineProvider } from '@mantine/core';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { useState } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api';
import { BusinessRulesPanel } from '../components/BusinessRulesPanel';
import type { ProjectConfig, TableConfig, TableDef } from '../types';

const BRANCH: TableDef = {
  id: { dataSource: null, schema: 'CORE', name: 'BRANCH' },
  columns: [
    {
      name: 'BRANCH_CODE',
      rawSqlType: 'CHAR(4)',
      logicalType: 'VARCHAR',
      length: 4,
      precision: null,
      scale: null,
      nullable: false,
      defaultExpression: null,
      identity: false,
      computed: false,
      temporal: false,
    },
    {
      name: 'PARENT_BRANCH',
      rawSqlType: 'CHAR(4)',
      logicalType: 'VARCHAR',
      length: 4,
      precision: null,
      scale: null,
      nullable: true,
      defaultExpression: null,
      identity: false,
      computed: false,
      temporal: false,
    },
    {
      name: 'REGION_CODE',
      rawSqlType: 'CHAR(2)',
      logicalType: 'VARCHAR',
      length: 2,
      precision: null,
      scale: null,
      nullable: false,
      defaultExpression: null,
      identity: false,
      computed: false,
      temporal: false,
    },
  ],
  primaryKeyColumns: ['BRANCH_CODE'],
  foreignKeys: [
    {
      name: 'FK_BRANCH_SELF',
      sourceTable: { dataSource: null, schema: 'CORE', name: 'BRANCH' },
      sourceColumns: ['PARENT_BRANCH'],
      targetTable: { dataSource: null, schema: 'CORE', name: 'BRANCH' },
      targetColumns: ['BRANCH_CODE'],
      logical: false,
    },
  ],
  checkConstraints: [],
};

const MEMBER: TableDef = {
  id: { dataSource: null, schema: 'CORE', name: 'MEMBER' },
  columns: [
    {
      name: 'MEMBER_ID',
      rawSqlType: 'INT',
      logicalType: 'INTEGER',
      length: null,
      precision: 10,
      scale: 0,
      nullable: false,
      defaultExpression: null,
      identity: true,
      computed: false,
      temporal: false,
    },
    {
      name: 'BRANCH_CODE',
      rawSqlType: 'CHAR(4)',
      logicalType: 'VARCHAR',
      length: 4,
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
      rawSqlType: 'VARCHAR(100)',
      logicalType: 'VARCHAR',
      length: 100,
      precision: null,
      scale: null,
      nullable: false,
      defaultExpression: null,
      identity: false,
      computed: false,
      temporal: false,
    },
    {
      name: 'STATUS',
      rawSqlType: 'VARCHAR(20)',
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
  primaryKeyColumns: ['MEMBER_ID'],
  foreignKeys: [
    {
      name: 'FK_MEMBER_BRANCH',
      sourceTable: { dataSource: null, schema: 'CORE', name: 'MEMBER' },
      sourceColumns: ['BRANCH_CODE'],
      targetTable: { dataSource: null, schema: 'CORE', name: 'BRANCH' },
      targetColumns: ['BRANCH_CODE'],
      logical: false,
    },
  ],
  checkConstraints: [],
};

const BASE_PROJECT_CONFIG: ProjectConfig = {
  name: 'banking-db2-zos',
  dialect: 'DB2_ZOS',
  locale: 'en-US',
  seed: 42,
  defaultRows: 50,
  edgeCaseRate: 0,
  chunkCommitSize: 1000,
  ddlFiles: ['schema.sql'],
  tables: {},
  invariants: [
    {
      name: 'Verify unique email',
      type: 'LOGICAL_UNIQUE',
      table: 'CORE.MEMBER',
      columns: ['EMAIL'],
    },
  ],
};

function PanelHarness({
  table,
  initialTc = {},
  canEdit = true,
  embedded = false,
  onJumpToTable = vi.fn(),
}: {
  table: TableDef;
  initialTc?: TableConfig;
  canEdit?: boolean;
  embedded?: boolean;
  onJumpToTable?: (tableKey: string) => void;
}) {
  const [tc, setTc] = useState<TableConfig>(initialTc);
  return (
    <MantineProvider env="test">
      <BusinessRulesPanel
        workspace="banking-db2-zos"
        projectConfig={BASE_PROJECT_CONFIG}
        table={table}
        allTables={[BRANCH, MEMBER]}
        tableConfig={tc}
        canEdit={canEdit}
        embedded={embedded}
        onUpdateTableConfig={(patch) => setTc((prev) => ({ ...prev, ...patch }))}
        onAddInvariant={vi.fn()}
        onJumpToTable={onJumpToTable}
      />
    </MantineProvider>
  );
}

describe('BusinessRulesPanel (Table Studio Rules Ledger + Full-Height Drawer)', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('shows clean empty state with a single primary CTA on a root table with 0 rules and filters drawer rail by eligibility', async () => {
    const onJump = vi.fn();
    render(<PanelHarness table={BRANCH} onJumpToTable={onJump} />);

    // Clean empty state — no wall of empty accordion bars and only ONE Add Rule CTA
    expect(screen.getByText('No business rules configured on BRANCH yet')).toBeVisible();
    expect(screen.getAllByRole('button', { name: /Add Rule/i })).toHaveLength(1);
    expect(screen.queryByRole('button', { name: /Preview Sample Rows/i })).not.toBeInTheDocument();

    // Child jump button navigates directly to MEMBER
    fireEvent.click(screen.getByRole('button', { name: 'MEMBER' }));
    expect(onJump).toHaveBeenCalledWith('CORE.MEMBER');

    // Clicking the single Add Rule CTA opens the full-height 2-pane Drawer with root-eligible patterns only
    fireEvent.click(screen.getByRole('button', { name: /Add Rule for BRANCH/i }));
    const drawer = await screen.findByRole('dialog');
    expect(within(drawer).getByText(/Table Business Rules — CORE\.BRANCH/i)).toBeVisible();
    expect(within(drawer).getByText('Org Chart / Tree Depth Limit')).toBeVisible();
    expect(within(drawer).queryByText('Child Row Count (By Parent)')).not.toBeInTheDocument();
    expect(drawer.querySelectorAll('.mantine-Accordion-item')).toHaveLength(0);
  });

  it('lists only configured rules in the frameless ledger, reflects Quality Gate status, removes rules, and opens Edit drawer', async () => {
    const previewSpy = vi.spyOn(api, 'previewTable').mockResolvedValue({
      table: 'CORE.MEMBER',
      columns: ['MEMBER_ID', 'EMAIL'],
      rows: [{ MEMBER_ID: 1, EMAIL: 'a@example.test' }],
    });

    const initialTc: TableConfig = {
      logicalUniqueKeys: [{ name: 'Unique email', columns: ['EMAIL'] }],
      parentCardinalityRules: [
        { name: 'North branch members', when: "#parent['REGION_CODE'] == 'N'", minPerParent: 2, maxPerParent: 5 },
      ],
    };

    render(<PanelHarness table={MEMBER} initialTc={initialTc} />);

    // Both active rules appear in the ledger with real Quality Gate badges (Verified vs Not gated)
    expect(screen.getByText('Unique email')).toBeVisible();
    expect(screen.getByText('North branch members')).toBeVisible();
    expect(screen.getByText('Verified')).toBeVisible();
    expect(screen.getByText('Not gated')).toBeVisible();
    expect(screen.getAllByRole('button', { name: /^Add Rule$/i })).toHaveLength(1);

    // Edit opens the 2-pane drawer focused on that rule and supports Test & Preview Rows
    fireEvent.click(screen.getAllByRole('button', { name: 'Edit' })[0]);
    const drawer = await screen.findByRole('dialog');
    expect(within(drawer).getByText(/Table Business Rules — CORE\.MEMBER/i)).toBeVisible();
    fireEvent.click(within(drawer).getByRole('button', { name: /Test & Preview Rows/i }));
    await waitFor(() => expect(previewSpy).toHaveBeenCalledTimes(1));
    expect(await within(drawer).findByText('a@example.test')).toBeVisible();
    fireEvent.click(within(drawer).getByRole('button', { name: 'Done' }));

    // Removing a rule updates the ledger immediately
    fireEvent.click(screen.getByRole('button', { name: 'Remove North branch members' }));
    expect(screen.queryByText('North branch members')).not.toBeInTheDocument();
    expect(screen.getByText('Unique email')).toBeVisible();
  });

  it('respects read-only VIEWER mode and renders directly without nested drawer in embedded mode', () => {
    const initialTc: TableConfig = {
      logicalUniqueKeys: [{ name: 'Unique email', columns: ['EMAIL'] }],
    };

    const { rerender } = render(<PanelHarness table={MEMBER} initialTc={initialTc} canEdit={false} />);
    expect(screen.queryByRole('button', { name: /Add Rule/i })).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: /Remove/i })).not.toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'View' })).toBeVisible();

    rerender(<PanelHarness table={MEMBER} initialTc={initialTc} embedded />);
    expect(screen.getByRole('button', { name: /Test & Preview Rows/i })).toBeVisible();
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
  });
});
