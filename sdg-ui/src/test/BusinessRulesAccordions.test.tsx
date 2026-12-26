import { Accordion, MantineProvider } from '@mantine/core';
import { fireEvent, render, screen } from '@testing-library/react';
import { useState } from 'react';
import { describe, expect, it, vi } from 'vitest';
import {
  CardinalityRuleAccordion,
  RowConstraintsAccordions,
  SelfRefHierarchyAccordion,
} from '../components/rules/ConstraintsAndHierarchyAccordions';
import { LifecycleRuleAccordion } from '../components/rules/LifecycleRuleAccordion';
import { RuleWizardForm } from '../components/rules/RuleWizardModal';
import type { WizardRuleKind } from '../components/rules/ruleOverviewSummaries';
import { SplitsAndIntervalsAccordions } from '../components/rules/SplitsAndIntervalsAccordions';
import { StateMachineRuleAccordion } from '../components/rules/StateMachineRuleAccordion';
import { type ColumnDef, formatTableId, type ProjectConfig, type TableConfig, type TableDef } from '../types';

function makeCol(name: string, logicalType: ColumnDef['logicalType'] = 'VARCHAR', nullable = true): ColumnDef {
  return {
    name,
    rawSqlType: logicalType,
    logicalType,
    length: logicalType === 'VARCHAR' ? 50 : null,
    precision: null,
    scale: null,
    nullable,
    defaultExpression: null,
    identity: false,
    computed: false,
    temporal: false,
  };
}

const PARENT: TableDef = {
  id: { dataSource: null, schema: 'CORE', name: 'ACCOUNTS' },
  columns: [
    makeCol('ACCOUNT_ID', 'BIGINT', false),
    makeCol('ORG_ID', 'BIGINT', false),
    makeCol('TIER', 'VARCHAR', false),
    makeCol('OPENED_AT', 'DATE', false),
    makeCol('BUDGET', 'DECIMAL', false),
  ],
  primaryKeyColumns: ['ACCOUNT_ID'],
  foreignKeys: [],
  checkConstraints: [],
};

const CHILD: TableDef = {
  id: { dataSource: null, schema: 'CORE', name: 'EVENTS' },
  columns: [
    makeCol('EVENT_ID', 'BIGINT', false),
    makeCol('ACCOUNT_ID', 'BIGINT', false),
    makeCol('BANK_ID', 'BIGINT', true),
    makeCol('ORG_ID', 'BIGINT', false),
    makeCol('SEQ_NO', 'INTEGER', false),
    makeCol('STATUS', 'VARCHAR', false),
    makeCol('AMOUNT', 'DECIMAL', false),
    makeCol('DC_FLAG', 'VARCHAR', false),
    makeCol('START_DATE', 'DATE', false),
    makeCol('END_DATE', 'DATE', false),
    makeCol('CARD_NO', 'VARCHAR', true),
    makeCol('IBAN_NO', 'VARCHAR', true),
  ],
  primaryKeyColumns: ['EVENT_ID'],
  foreignKeys: [
    {
      name: 'FK_EV_ACCT',
      sourceTable: { dataSource: null, schema: 'CORE', name: 'EVENTS' },
      sourceColumns: ['ACCOUNT_ID'],
      targetTable: { dataSource: null, schema: 'CORE', name: 'ACCOUNTS' },
      targetColumns: ['ACCOUNT_ID'],
      logical: false,
    },
    {
      name: 'FK_EV_BANK',
      sourceTable: { dataSource: null, schema: 'CORE', name: 'EVENTS' },
      sourceColumns: ['BANK_ID'],
      targetTable: { dataSource: null, schema: 'CORE', name: 'ACCOUNTS' },
      targetColumns: ['ACCOUNT_ID'],
      logical: false,
    },
  ],
  checkConstraints: [],
};

const ALL_TABLES = [PARENT, CHILD];
const TABLE_BY_KEY = new Map(ALL_TABLES.map((t) => [formatTableId(t.id), t]));
const COL_OPTS = CHILD.columns.map((c) => c.name);
const NULLABLE_OPTS = CHILD.columns.filter((c) => c.nullable).map((c) => c.name);
const NUM_OPTS = ['SEQ_NO', 'AMOUNT'];
const DATE_OPTS = ['START_DATE', 'END_DATE'];
const ANCHOR_OPTS = [
  { value: '__NONE__', label: 'No anchor' },
  { value: 'col::OPENED_AT', label: 'ACCOUNTS.OPENED_AT' },
];

describe('Business Rules Accordions & RuleWizardForm', () => {
  it('exercises CardinalityRuleAccordion, RowConstraintsAccordions (XOR, Unique, Row Rules), and SelfRefHierarchyAccordion', () => {
    const onAddInv = vi.fn();
    const onUndo = vi.fn();

    function Harness() {
      const [cfg, setCfg] = useState<TableConfig>({
        mode: 'GENERATE',
        columns: {},
        parentCardinalityRules: [
          {
            name: 'Enterprise seats',
            when: "#parent['TIER'] == 'ENT'",
            minPerParent: 2,
            maxPerParent: 5,
            cardinalityDistribution: 'POISSON',
            cardinalityMean: 3,
            columnOverrides: { STATUS: { type: 'CONSTANT', constantValue: 'VIP' } },
          },
        ],
        exclusiveGroups: [{ name: 'Pay XOR', columns: ['CARD_NO', 'IBAN_NO'], required: true }],
        logicalUniqueKeys: [{ name: 'Active uniq', columns: ['ORG_ID', 'STATUS'], where: "#row['STATUS'] == 'OPEN'" }],
        rowInvariants: [{ name: 'Positive', expression: "#row['AMOUNT'] > 0" }],
        selfRefHierarchy: { maxDepth: 4, rootRate: 0.15 },
      });
      return (
        <MantineProvider env="test">
          <Accordion multiple defaultValue={['cardinality', 'xor', 'unique', 'row-rules', 'hierarchy']}>
            <CardinalityRuleAccordion
              tableName="EVENTS"
              tableKey="CORE.EVENTS"
              pcrRules={cfg.parentCardinalityRules ?? []}
              drivingParentKey="CORE.ACCOUNTS"
              columnOptions={COL_OPTS}
              parentColumnOptions={['TIER', 'BUDGET']}
              parentSources={[{ fkColumn: 'ACCOUNT_ID', parentName: 'ACCOUNTS', isDriving: true, columns: ['TIER'] }]}
              canEdit
              autoVerify
              onUpdateTableConfig={(p) => setCfg((c) => ({ ...c, ...p }))}
              onAddInvariant={onAddInv}
              onShowUndoDelete={onUndo}
            />
            <RowConstraintsAccordions
              tableKey="CORE.EVENTS"
              columnOptions={COL_OPTS}
              nullableColumnOptions={NULLABLE_OPTS}
              exclusiveGroups={cfg.exclusiveGroups ?? []}
              logicalUniques={cfg.logicalUniqueKeys ?? []}
              rowInvariants={cfg.rowInvariants ?? []}
              canEdit
              autoVerify
              onUpdateTableConfig={(p) => setCfg((c) => ({ ...c, ...p }))}
              onAddInvariant={onAddInv}
              onShowUndoDelete={onUndo}
            />
            <SelfRefHierarchyAccordion
              selfRef={cfg.selfRefHierarchy}
              canEdit
              onUpdateTableConfig={(p) => setCfg((c) => ({ ...c, ...p }))}
              onShowUndoDelete={onUndo}
            />
          </Accordion>
        </MantineProvider>
      );
    }

    const { container } = render(<Harness />);

    const editBtns = () =>
      Array.from(container.querySelectorAll('svg.lucide-pencil')).map((el) => el.closest('button')!);
    const delBtns = () => Array.from(container.querySelectorAll('button.sdg-danger-hover'));

    // Cardinality: edit, update, add new rule (with autoVerify), delete
    fireEvent.click(editBtns()[0]);
    fireEvent.click(screen.getByRole('button', { name: 'Update Rule' }));
    fireEvent.click(screen.getByRole('button', { name: 'Add Rule' }));
    expect(onAddInv).toHaveBeenCalledWith(expect.objectContaining({ type: 'PARENT_CHILD_CARDINALITY' }));
    fireEvent.click(delBtns()[0]);

    // XOR: edit, toggle required, update, delete
    fireEvent.click(editBtns()[1]);
    fireEvent.click(screen.getByLabelText('Required'));
    fireEvent.click(screen.getByRole('button', { name: 'Update XOR' }));
    expect(screen.getByText('AT MOST 1')).toBeVisible();
    fireEvent.click(delBtns()[1]);

    // Logical Unique: edit, update, delete
    fireEvent.click(editBtns()[1]);
    fireEvent.click(screen.getByRole('button', { name: 'Update Unique Key' }));
    fireEvent.click(delBtns()[1]);

    // Row rule: edit, update, delete
    fireEvent.click(editBtns()[1]);
    fireEvent.click(screen.getByRole('button', { name: 'Update Row Rule' }));
    fireEvent.click(delBtns()[1]);

    // SelfRefHierarchy: remove limit
    fireEvent.click(screen.getByRole('button', { name: /Remove Limit/i }));
    expect(onUndo).toHaveBeenCalled();
  });

  it('exercises SplitsAndIntervalsAccordions (Splits, Scoped FKs, Non-Overlapping Ranges)', () => {
    const onAddInv = vi.fn();
    const onUndo = vi.fn();

    function Harness() {
      const [cfg, setCfg] = useState<TableConfig>({
        mode: 'GENERATE',
        columns: {},
        siblingSplits: [{ name: 'Split 100', mode: 'PARTITION', column: 'AMOUNT', targetTotal: 100 }],
        scopedForeignKeys: [
          {
            name: 'Same Org',
            fkColumns: ['BANK_ID'],
            matchColumn: 'ORG_ID',
            localColumn: 'ORG_ID',
            fallbackPolicy: 'ERROR',
          },
        ],
        nonOverlappingRanges: [
          {
            name: 'No overlap',
            startColumn: 'START_DATE',
            endColumn: 'END_DATE',
            minDurationDays: 2,
            maxDurationDays: 5,
            maxConcurrent: 2,
            partitionColumns: ['ORG_ID'],
          },
        ],
      });
      return (
        <MantineProvider env="test">
          <Accordion multiple defaultValue={['splits', 'scoped-fk', 'intervals']}>
            <SplitsAndIntervalsAccordions
              tableKey="CORE.EVENTS"
              allTables={ALL_TABLES}
              hasParentFks
              externalParentFks={CHILD.foreignKeys}
              drivingParentKey="CORE.ACCOUNTS"
              drivingParentName="ACCOUNTS"
              columnOptions={COL_OPTS}
              numericColumnOptions={NUM_OPTS}
              dateColumnOptions={DATE_OPTS}
              parentNumericColumnOptions={['BUDGET']}
              anchorDropdownData={ANCHOR_OPTS}
              siblingSplits={cfg.siblingSplits ?? []}
              scopedFks={cfg.scopedForeignKeys ?? []}
              nonOverlappingRanges={cfg.nonOverlappingRanges ?? []}
              canEdit
              autoVerify
              onUpdateTableConfig={(p) => setCfg((c) => ({ ...c, ...p }))}
              onAddInvariant={onAddInv}
              onShowUndoDelete={onUndo}
            />
          </Accordion>
        </MantineProvider>
      );
    }

    const { container } = render(<Harness />);

    const editBtns = () =>
      Array.from(container.querySelectorAll('svg.lucide-pencil')).map((el) => el.closest('button')!);
    const delBtns = () => Array.from(container.querySelectorAll('button.sdg-danger-hover'));

    // Sibling splits: edit, update, add new (autoVerify), delete
    fireEvent.click(editBtns()[0]);
    fireEvent.click(screen.getByRole('button', { name: 'Update Split' }));
    fireEvent.click(screen.getByRole('button', { name: 'Add Split Rule' }));
    expect(onAddInv).toHaveBeenCalledWith(expect.objectContaining({ type: 'SIBLING_SUM' }));
    fireEvent.click(delBtns()[0]);

    // Scoped FK: edit, update, delete
    fireEvent.click(editBtns()[1]);
    fireEvent.click(screen.getByRole('button', { name: 'Update Same-Owner FK' }));
    fireEvent.click(delBtns()[1]);

    // Non-overlapping ranges: edit, toggle contiguous & biz days, update, add new, delete
    fireEvent.click(editBtns()[1]);
    fireEvent.change(screen.getByLabelText(/Max End Date/i), { target: { value: 'COALESCE(parent.end_date, TODAY)' } });
    fireEvent.click(screen.getByLabelText(/Back-to-back/i));
    fireEvent.click(screen.getByLabelText(/Business days/i));
    fireEvent.click(screen.getByRole('button', { name: 'Update Schedule' }));
    expect(screen.getByText('Contiguous')).toBeVisible();
    expect(screen.getByText(/COALESCE\(parent\.end_date, TODAY\)/)).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: 'Add Schedule' }));
    expect(onAddInv).toHaveBeenCalledWith(expect.objectContaining({ type: 'NON_OVERLAPPING_RANGE' }));
    fireEvent.click(delBtns()[1]);
  });

  it('supports FX_BALANCED_PAIRS with when guard and dotted m-hop Scoped FK paths', () => {
    const onUndo = vi.fn();

    function Harness() {
      const [cfg, setCfg] = useState<TableConfig>({ mode: 'GENERATE', columns: {} });
      return (
        <MantineProvider env="test">
          <Accordion multiple defaultValue={['splits', 'scoped-fk']}>
            <SplitsAndIntervalsAccordions
              tableKey="CORE.EVENTS"
              allTables={ALL_TABLES}
              hasParentFks
              externalParentFks={CHILD.foreignKeys}
              drivingParentKey="CORE.ACCOUNTS"
              drivingParentName="ACCOUNTS"
              columnOptions={COL_OPTS}
              numericColumnOptions={NUM_OPTS}
              dateColumnOptions={DATE_OPTS}
              parentNumericColumnOptions={['BUDGET']}
              parentColumnOptions={['TIER', 'ORG_ID']}
              parentSources={[
                { fkColumn: 'ACCOUNT_ID', parentName: 'ACCOUNTS', isDriving: true, columns: ['TIER', 'ORG_ID'] },
              ]}
              anchorDropdownData={ANCHOR_OPTS}
              siblingSplits={cfg.siblingSplits ?? []}
              scopedFks={cfg.scopedForeignKeys ?? []}
              nonOverlappingRanges={cfg.nonOverlappingRanges ?? []}
              canEdit
              autoVerify={false}
              onUpdateTableConfig={(p) => setCfg((c) => ({ ...c, ...p }))}
              onShowUndoDelete={onUndo}
            />
          </Accordion>
        </MantineProvider>
      );
    }

    render(<Harness />);

    fireEvent.click(screen.getByRole('textbox', { name: 'Split Behavior' }));
    fireEvent.click(screen.getByRole('option', { name: /Multi-Currency FX Balanced Pairs/i }));
    fireEvent.change(screen.getByLabelText('Rule Name', { selector: 'input[placeholder="Cost-center 100% split"]' }), {
      target: { value: 'FX Ledger' },
    });
    fireEvent.change(screen.getByLabelText('Base Currency'), { target: { value: 'eur' } });
    fireEvent.click(screen.getByRole('button', { name: 'Add Split Rule' }));
    expect(screen.getByText('FX Balanced (EUR)')).toBeVisible();

    fireEvent.click(screen.getByRole('textbox', { name: 'Foreign Key Column to Restrict' }));
    fireEvent.click(screen.getByRole('option', { name: /BANK_ID → ACCOUNTS/i }));
    fireEvent.change(screen.getByLabelText('Target dotted owner path'), {
      target: { value: 'parent.branch_id.org_id' },
    });
    fireEvent.change(screen.getByLabelText('Local dotted owner path'), {
      target: { value: 'fk.account_id.org_id' },
    });
    fireEvent.click(screen.getByRole('button', { name: 'Add Same-Owner FK' }));
    expect(screen.getByText(/parent\.branch_id\.org_id/)).toBeVisible();
  });

  it('exercises StateMachineRuleAccordion add/edit/remove', () => {
    const onAddInv = vi.fn();
    const onUndo = vi.fn();

    function Harness() {
      const [cfg, setCfg] = useState<TableConfig>({ mode: 'GENERATE', columns: {} });
      return (
        <MantineProvider env="test">
          <Accordion multiple defaultValue={['state-machine']}>
            <StateMachineRuleAccordion
              tableName="EVENTS"
              tableKey="CORE.EVENTS"
              stateMachine={cfg.stateMachine}
              canEdit
              autoVerify
              parentTableOptions={['CORE.ACCOUNTS']}
              drivingParentKey="CORE.ACCOUNTS"
              columnOptions={COL_OPTS}
              dateColumnOptions={DATE_OPTS}
              parentColumnOptions={['TIER']}
              parentSources={[]}
              anchorDropdownData={ANCHOR_OPTS}
              onUpdateTableConfig={(p) => setCfg((c) => ({ ...c, ...p }))}
              onAddInvariant={onAddInv}
              onShowUndoDelete={onUndo}
            />
          </Accordion>
        </MantineProvider>
      );
    }

    render(<Harness />);

    // State Machine: add initial state with a transition branch -> triggers autoVerify STATE_MACHINE
    fireEvent.change(screen.getByLabelText('State Name'), { target: { value: 'SUBMITTED' } });
    fireEvent.change(screen.getByLabelText('Target State'), { target: { value: 'APPROVED' } });
    fireEvent.click(screen.getByRole('button', { name: 'Add Branch' }));
    fireEvent.click(screen.getByRole('button', { name: 'Add State' }));
    expect(onAddInv).toHaveBeenCalledWith(expect.objectContaining({ type: 'STATE_MACHINE' }));

    // Add terminal state, then remove whole state machine via popover
    fireEvent.change(screen.getByLabelText('State Name'), { target: { value: 'APPROVED' } });
    fireEvent.click(screen.getByLabelText(/Terminal \(End State\)/i));
    fireEvent.click(screen.getByRole('button', { name: 'Add State' }));
    expect(screen.getByText('2 statuses')).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: 'Remove State Machine' }));
    fireEvent.click(screen.getByRole('button', { name: 'Remove' }));
    expect(onUndo).toHaveBeenCalled();
  });

  it('exercises LifecycleRuleAccordion add/toggle/remove', () => {
    const onUndo = vi.fn();

    function Harness() {
      const [cfg, setCfg] = useState<TableConfig>({
        mode: 'GENERATE',
        columns: {},
        lifecycleChain: {
          parentTable: 'CORE.ACCOUNTS',
          sequenceColumn: 'SEQ_NO',
          dateColumn: 'START_DATE',
          anchorDateExpression: "#parent['OPENED_AT']",
          steps: [
            {
              name: 'Created',
              minCount: 1,
              maxCount: 1,
              columnOverrides: { STATUS: { type: 'CONSTANT', constantValue: 'NEW' } },
            },
            { name: 'Closed', minCount: 0, maxCount: 1, probability: 0.5 },
          ],
        },
      });
      return (
        <MantineProvider env="test">
          <Accordion multiple defaultValue={['lifecycle']}>
            <LifecycleRuleAccordion
              lifecycle={cfg.lifecycleChain}
              canEdit
              parentTableOptions={['CORE.ACCOUNTS']}
              drivingParentKey="CORE.ACCOUNTS"
              columnOptions={COL_OPTS}
              dateColumnOptions={DATE_OPTS}
              parentColumnOptions={['TIER']}
              parentSources={[]}
              anchorDropdownData={ANCHOR_OPTS}
              onUpdateTableConfig={(p) => setCfg((c) => ({ ...c, ...p }))}
              onShowUndoDelete={onUndo}
            />
          </Accordion>
        </MantineProvider>
      );
    }

    render(<Harness />);

    fireEvent.click(screen.getByLabelText(/Snap lifecycle dates to business days/i));
    fireEvent.change(screen.getByLabelText('Step Name'), { target: { value: 'Archived' } });
    fireEvent.click(screen.getByRole('button', { name: 'Add Step' }));
    expect(screen.getByText('3 steps')).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: 'Remove Entire Lifecycle' }));
    fireEvent.click(screen.getByRole('button', { name: 'Delete All' }));
    expect(onUndo).toHaveBeenCalled();
  });

  it('renders RuleWizardForm across all 8 wizard kinds', () => {
    const kinds: WizardRuleKind[] = [
      'cardinality',
      'lifecycle',
      'state-machine',
      'split',
      'scoped-fk',
      'intervals',
      'xor',
      'unique',
    ];
    const config: ProjectConfig = {
      name: 'demo',
      dialect: 'POSTGRESQL',
      locale: 'en-US',
      seed: 1,
      defaultRows: 100,
      edgeCaseRate: 0.05,
      chunkCommitSize: 1000,
      ddlFiles: [],
      tables: {},
    };
    const onConfigChange = vi.fn();
    const onClose = vi.fn();

    const { rerender } = render(
      <MantineProvider env="test">
        <RuleWizardForm
          key="cardinality-1"
          wizardKind="cardinality"
          tables={ALL_TABLES}
          tableByKey={TABLE_BY_KEY}
          config={config}
          onConfigChange={onConfigChange}
          onClose={onClose}
        />
      </MantineProvider>
    );

    kinds.forEach((kind, i) => {
      rerender(
        <MantineProvider env="test">
          <RuleWizardForm
            key={`${kind}-${i + 1}`}
            wizardKind={kind}
            tables={ALL_TABLES}
            tableByKey={TABLE_BY_KEY}
            config={config}
            onConfigChange={onConfigChange}
            onClose={onClose}
          />
        </MantineProvider>
      );
      expect(screen.getByRole('button', { name: 'Create Business Rule' })).toBeVisible();
    });

    // Save on lifecycle (has defaults populated)
    rerender(
      <MantineProvider env="test">
        <RuleWizardForm
          key="lifecycle-99"
          wizardKind="lifecycle"
          tables={ALL_TABLES}
          tableByKey={TABLE_BY_KEY}
          config={config}
          onConfigChange={onConfigChange}
          onClose={onClose}
        />
      </MantineProvider>
    );
    fireEvent.click(screen.getByRole('button', { name: 'Create Business Rule' }));
    expect(onConfigChange).toHaveBeenCalled();
    expect(onClose).toHaveBeenCalled();
  });
});
