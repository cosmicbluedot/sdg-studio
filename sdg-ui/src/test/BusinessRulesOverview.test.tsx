import { MantineProvider } from '@mantine/core';
import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { BusinessRulesOverview } from '../components/BusinessRulesOverview';
import { RULE_GUIDE_META, type RuleGuideId } from '../components/RuleExamplePopover';
import type { ProjectConfig, SchemaResponse, TableDef } from '../types';

const ACCOUNTS_TABLE: TableDef = {
  id: { dataSource: null, schema: 'CORE', name: 'ACCOUNTS' },
  columns: [
    {
      name: 'ACCOUNT_ID',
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
      name: 'PLAN_TIER',
      rawSqlType: 'VARCHAR',
      logicalType: 'VARCHAR',
      length: 32,
      precision: null,
      scale: null,
      nullable: false,
      defaultExpression: null,
      identity: false,
      computed: false,
      temporal: false,
    },
    {
      name: 'OPENED_DATE',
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
  ],
  primaryKeyColumns: ['ACCOUNT_ID'],
  foreignKeys: [],
  checkConstraints: [],
};

const ACCOUNT_EVENTS_TABLE: TableDef = {
  id: { dataSource: null, schema: 'CORE', name: 'ACCOUNT_EVENTS' },
  columns: [
    {
      name: 'EVENT_ID',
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
      name: 'ACCOUNT_ID',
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
      name: 'SEQ_NO',
      rawSqlType: 'INTEGER',
      logicalType: 'INTEGER',
      length: null,
      precision: 10,
      scale: 0,
      nullable: false,
      defaultExpression: null,
      identity: false,
      computed: false,
      temporal: false,
    },
    {
      name: 'EVENT_TYPE',
      rawSqlType: 'VARCHAR',
      logicalType: 'VARCHAR',
      length: 32,
      precision: null,
      scale: null,
      nullable: false,
      defaultExpression: null,
      identity: false,
      computed: false,
      temporal: false,
    },
    {
      name: 'EVENT_DATE',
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
      name: 'EXTERNAL_REF',
      rawSqlType: 'VARCHAR',
      logicalType: 'VARCHAR',
      length: 64,
      precision: null,
      scale: null,
      nullable: true,
      defaultExpression: null,
      identity: false,
      computed: false,
      temporal: false,
    },
  ],
  primaryKeyColumns: ['EVENT_ID'],
  foreignKeys: [
    {
      name: 'FK_ACCOUNT_EVENTS_ACCOUNT',
      sourceTable: { dataSource: null, schema: 'CORE', name: 'ACCOUNT_EVENTS' },
      sourceColumns: ['ACCOUNT_ID'],
      targetTable: { dataSource: null, schema: 'CORE', name: 'ACCOUNTS' },
      targetColumns: ['ACCOUNT_ID'],
      logical: false,
    },
  ],
  checkConstraints: [],
};

const MULTI_TABLE_SCHEMA: SchemaResponse = {
  workspace: 'billing-core',
  dialect: 'POSTGRESQL',
  dataSources: [],
  tables: [ACCOUNTS_TABLE, ACCOUNT_EVENTS_TABLE],
  plan: {
    insertOrder: [
      { table: ACCOUNTS_TABLE, mode: 'GENERATE', targetRows: 100 },
      { table: ACCOUNT_EVENTS_TABLE, mode: 'GENERATE', targetRows: 300 },
    ],
    deleteOrder: [ACCOUNT_EVENTS_TABLE.id, ACCOUNTS_TABLE.id],
    deferredCycleUpdates: [],
  },
  validationIssues: [],
  diff: null,
};

const MOCK_CONFIG: ProjectConfig = {
  name: 'billing-core',
  dialect: 'POSTGRESQL',
  seed: 42,
  defaultRows: 100,
  edgeCaseRate: 0.05,
  chunkCommitSize: 1000,
  ddlFiles: ['schema.sql'],
  invariants: [
    {
      name: 'Verify lifecycle on ACCOUNT_EVENTS',
      type: 'LIFECYCLE_ORDER',
      table: 'CORE.ACCOUNT_EVENTS',
      orderByColumn: 'SEQ_NO',
      monotonicDateColumn: 'EVENT_DATE',
    },
  ],
  tables: {
    'CORE.ACCOUNTS': {
      mode: 'GENERATE',
      columns: {},
    },
    'CORE.ACCOUNT_EVENTS': {
      mode: 'GENERATE',
      columns: {},
      lifecycleChain: {
        parentTable: 'CORE.ACCOUNTS',
        sequenceColumn: 'SEQ_NO',
        dateColumn: 'EVENT_DATE',
        steps: [
          {
            name: 'CREATED',
            minCount: 1,
            maxCount: 1,
            columnOverrides: {
              EVENT_TYPE: { type: 'CONSTANT', constantValue: 'CREATED' },
            },
          },
          {
            name: 'CLOSED',
            minCount: 0,
            maxCount: 1,
            columnOverrides: {
              EVENT_TYPE: { type: 'CONSTANT', constantValue: 'CLOSED' },
            },
          },
        ],
      },
      logicalUniqueKeys: [
        {
          name: 'One active external ref per account',
          columns: ['ACCOUNT_ID', 'EXTERNAL_REF'],
          where: "#row['EVENT_TYPE'] == 'CREATED'",
        },
      ],
    },
  },
};

const CATALOG_PATTERN_IDS: RuleGuideId[] = [
  'cardinality',
  'lifecycle',
  'state-machine',
  'splits',
  'scoped-fk',
  'intervals',
  'xor',
  'unique',
  'linked-columns',
  'null-groups',
  'time-series',
  'cat-deps',
];

function renderOverview() {
  const callbacks = {
    onConfigChange: vi.fn(),
    onSaveConfig: vi.fn<(updated: ProjectConfig) => Promise<void>>().mockResolvedValue(undefined),
    onRevertConfig: vi.fn(),
    onJumpToTable: vi.fn(),
  };

  render(
    <MantineProvider env="test">
      <BusinessRulesOverview
        workspace="billing-core"
        schema={MULTI_TABLE_SCHEMA}
        config={MOCK_CONFIG}
        isDirty={false}
        canEdit
        {...callbacks}
      />
    </MantineProvider>
  );

  return callbacks;
}

describe('BusinessRulesOverview', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('displays active rule summaries in frameless ledger and exposes all 12 patterns in the 2-pane Composer Drawer', async () => {
    const user = userEvent.setup();
    renderOverview();

    expect(screen.getByText('2 active rules')).toBeInTheDocument();
    expect(screen.getByText('1 CI checks')).toBeInTheDocument();

    expect(screen.getByText('Ordered timeline (2 steps)')).toBeInTheDocument();
    expect(screen.getByText('1× CREATED → 0–1× CLOSED')).toBeInTheDocument();
    expect(screen.getByText('One active external ref per account')).toBeInTheDocument();
    expect(screen.getByText('Unique (ACCOUNT_ID, EXTERNAL_REF) when EVENT_TYPE = CREATED')).toBeInTheDocument();

    // Opening + New Business Rule reveals all 12 patterns inside the 2-pane Drawer
    await user.click(screen.getByRole('button', { name: 'New Business Rule' }));
    expect(await screen.findByRole('dialog')).toBeVisible();
    expect(CATALOG_PATTERN_IDS).toHaveLength(12);
    for (const id of CATALOG_PATTERN_IDS) {
      expect(screen.getAllByText(RULE_GUIDE_META[id].title).length).toBeGreaterThanOrEqual(1);
    }
  });

  it('opens the 2-pane Composer Drawer when clicking New Business Rule and creates a rule', async () => {
    const user = userEvent.setup();
    const { onConfigChange } = renderOverview();

    await user.click(screen.getByRole('button', { name: 'New Business Rule' }));

    expect(await screen.findByRole('dialog')).toBeVisible();
    expect(screen.getByText('1. Which child table should this rule apply to?')).toBeInTheDocument();
    expect(screen.getByText('CORE.ACCOUNTS')).toBeInTheDocument();

    await user.type(screen.getByLabelText('Rule Name (optional)'), 'Enterprise events');
    await user.click(screen.getByRole('button', { name: 'Create Business Rule' }));

    expect(onConfigChange).toHaveBeenCalledTimes(1);
    const updatedConfig = onConfigChange.mock.calls[0][0] as ProjectConfig;
    expect(updatedConfig.tables['CORE.ACCOUNT_EVENTS'].parentCardinalityRules).toEqual([
      {
        name: 'Enterprise events',
        when: undefined,
        minPerParent: 1,
        maxPerParent: 4,
      },
    ]);
    expect(updatedConfig.invariants).toHaveLength(2);
  });

  it('opens the rule editor drawer when clicking Edit Rule and supports jumping to full table', async () => {
    const user = userEvent.setup();
    const { onJumpToTable } = renderOverview();

    const editButtons = screen.getAllByRole('button', { name: 'Edit Rule' });
    expect(editButtons).toHaveLength(2);

    await user.click(editButtons[0]);

    const openFullTableBtn = await screen.findByRole('button', { name: 'Open Full Table' });
    expect(openFullTableBtn).toBeVisible();
    expect(screen.getByText('Business Rules')).toBeVisible();
    expect(screen.getByRole('button', { name: 'Test & Preview Rows' })).toBeVisible();
    expect(screen.getByText('2. Ordered Steps (Executed Top-to-Bottom per Parent)')).toBeVisible();

    await user.click(openFullTableBtn);
    expect(onJumpToTable).toHaveBeenCalledTimes(1);
    expect(onJumpToTable).toHaveBeenCalledWith('CORE.ACCOUNT_EVENTS', 'lifecycle');
  });
});
