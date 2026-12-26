import { MantineProvider } from '@mantine/core';
import { fireEvent, render, screen } from '@testing-library/react';
import { useState } from 'react';
import { describe, expect, it, vi } from 'vitest';
import { DagEdgesEditor } from '../components/rules/DagEdgesEditor';
import { PolymorphicFkEditor } from '../components/rules/PolymorphicFkEditor';
import { buildRuleSummaries } from '../components/rules/ruleOverviewSummaries';
import { StateAccumulatorsEditor } from '../components/rules/StateAccumulatorsEditor';
import type { ColumnDef, ProjectConfig, TableConfig, TableDef } from '../types';

function makeCol(name: string, logicalType: ColumnDef['logicalType'] = 'VARCHAR'): ColumnDef {
  return {
    name,
    rawSqlType: logicalType,
    logicalType,
    length: logicalType === 'VARCHAR' ? 50 : null,
    precision: null,
    scale: logicalType === 'DECIMAL' ? 2 : null,
    nullable: false,
    defaultExpression: null,
    identity: false,
    computed: false,
    temporal: false,
  };
}

const ORDERS: TableDef = {
  id: { dataSource: null, schema: 'CORE', name: 'ORDERS' },
  columns: [makeCol('ORDER_ID', 'BIGINT'), makeCol('TENANT_ID', 'BIGINT')],
  primaryKeyColumns: ['ORDER_ID'],
  foreignKeys: [],
  checkConstraints: [],
};

const LEDGER: TableDef = {
  id: { dataSource: null, schema: 'CORE', name: 'LEDGER' },
  columns: [
    makeCol('ID', 'BIGINT'),
    makeCol('DELTA', 'DECIMAL'),
    makeCol('BAL_BEFORE', 'DECIMAL'),
    makeCol('BAL_AFTER', 'DECIMAL'),
    makeCol('SRC_ID', 'BIGINT'),
    makeCol('TGT_ID', 'BIGINT'),
    makeCol('ENTITY_TYPE', 'VARCHAR'),
    makeCol('ENTITY_ID', 'BIGINT'),
    makeCol('TENANT_ID', 'BIGINT'),
  ],
  primaryKeyColumns: ['ID'],
  foreignKeys: [],
  checkConstraints: [],
};

describe('v0.8 Invariant Rule Editors (StateAccumulators, DagEdges, PolymorphicFk)', () => {
  it('adds, edits, and deletes StateAccumulatorsEditor rules', () => {
    const onUndo = vi.fn();

    function Harness() {
      const [cfg, setCfg] = useState<TableConfig>({
        mode: 'GENERATE',
        columns: {},
        stateAccumulators: [
          {
            name: 'Account Balance',
            deltaColumn: 'DELTA',
            balanceBeforeColumn: 'BAL_BEFORE',
            balanceAfterColumn: 'BAL_AFTER',
            initialBalance: 100,
            minBalance: 0,
            scale: 2,
          },
        ],
      });
      return (
        <MantineProvider env="test">
          <StateAccumulatorsEditor
            tableConfig={cfg}
            columnOptions={LEDGER.columns.map((c) => c.name)}
            numericColumnOptions={['DELTA', 'BAL_BEFORE', 'BAL_AFTER']}
            parentTableOptions={['CORE.ORDERS']}
            drivingParentKey="CORE.ORDERS"
            canEdit
            onUpdateTableConfig={(p) => setCfg((c) => ({ ...c, ...p }))}
            onShowUndoDelete={onUndo}
          />
        </MantineProvider>
      );
    }

    render(<Harness />);
    expect(screen.getByText('Account Balance')).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: 'Edit accumulator' }));
    fireEvent.change(screen.getByLabelText('Rule Name'), { target: { value: 'Updated Balance' } });
    fireEvent.change(screen.getByLabelText('Min Balance Expression (opt)'), {
      target: { value: "#parent['overdraft_floor']" },
    });
    fireEvent.change(screen.getByLabelText('Max Balance Expression (opt)'), {
      target: { value: "#parent['credit_limit']" },
    });
    fireEvent.click(screen.getByRole('button', { name: 'Update Balance Rule' }));
    expect(screen.getByText('Updated Balance')).toBeVisible();
    expect(screen.getByText(/#parent\['overdraft_floor'\] \.\. #parent\['credit_limit'\]/)).toBeVisible();

    // Re-opening edit preserves existing minBalanceExpression & maxBalanceExpression
    fireEvent.click(screen.getAllByRole('button', { name: 'Edit accumulator' })[0]);
    expect(screen.getByLabelText('Min Balance Expression (opt)')).toHaveValue("#parent['overdraft_floor']");
    expect(screen.getByLabelText('Max Balance Expression (opt)')).toHaveValue("#parent['credit_limit']");
    fireEvent.click(screen.getByRole('button', { name: /Cancel Edit/i }));

    fireEvent.change(screen.getByLabelText('Rule Name'), { target: { value: 'Second Balance' } });
    fireEvent.click(screen.getByRole('button', { name: 'Add Balance Rule' }));
    expect(screen.getByText('Second Balance')).toBeVisible();

    fireEvent.click(screen.getAllByRole('button', { name: 'Delete accumulator' })[0]);
    expect(onUndo).toHaveBeenCalled();
  });

  it('adds, edits, and deletes DagEdgesEditor rules', () => {
    const onUndo = vi.fn();

    function Harness() {
      const [cfg, setCfg] = useState<TableConfig>({
        mode: 'GENERATE',
        columns: {},
        dagEdges: [{ name: 'Dep DAG', sourceColumn: 'SRC_ID', targetColumn: 'TGT_ID', enforceAcyclic: true }],
      });
      return (
        <MantineProvider env="test">
          <DagEdgesEditor
            tableConfig={cfg}
            columnOptions={['ID', 'SRC_ID', 'TGT_ID']}
            canEdit
            onUpdateTableConfig={(p) => setCfg((c) => ({ ...c, ...p }))}
            onShowUndoDelete={onUndo}
          />
        </MantineProvider>
      );
    }

    render(<Harness />);
    expect(screen.getByText('Dep DAG')).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: 'Edit DAG edge' }));
    fireEvent.change(screen.getByLabelText('Rule Name'), { target: { value: 'Task DAG' } });
    fireEvent.click(screen.getByRole('button', { name: 'Update DAG Edge' }));
    expect(screen.getByText('Task DAG')).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: 'Delete DAG edge' }));
    expect(onUndo).toHaveBeenCalled();
  });

  it('adds, edits, and deletes PolymorphicFkEditor rules with weights and tenant scope', () => {
    const onUndo = vi.fn();

    function Harness() {
      const [cfg, setCfg] = useState<TableConfig>({
        mode: 'GENERATE',
        columns: {},
        polymorphicForeignKeys: [
          {
            discriminatorColumn: 'ENTITY_TYPE',
            targetColumn: 'ENTITY_ID',
            matchColumn: 'TENANT_ID',
            localColumn: 'TENANT_ID',
            weights: { ORDER: 80 },
            targets: { ORDER: { table: 'CORE.ORDERS', column: 'ORDER_ID' } },
          },
        ],
      });
      return (
        <MantineProvider env="test">
          <PolymorphicFkEditor
            allTables={[ORDERS, LEDGER]}
            tableConfig={cfg}
            columnOptions={LEDGER.columns.map((c) => c.name)}
            canEdit
            onUpdateTableConfig={(p) => setCfg((c) => ({ ...c, ...p }))}
            onShowUndoDelete={onUndo}
          />
        </MantineProvider>
      );
    }

    render(<Harness />);
    expect(screen.getByText(/ORDER→CORE\.ORDERS\.ORDER_ID \(w=80\)/)).toBeVisible();
    expect(screen.getByText('scope: TENANT_ID=TENANT_ID')).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: 'Edit polymorphic FK' }));
    fireEvent.click(screen.getByRole('button', { name: /Add Target/i }));
    fireEvent.click(screen.getByRole('button', { name: 'Update Polymorphic FK' }));

    fireEvent.click(screen.getByRole('button', { name: 'Delete polymorphic FK' }));
    expect(onUndo).toHaveBeenCalled();
  });

  it('summarizes stateAccumulators, dagEdges, and polymorphicForeignKeys in buildRuleSummaries', () => {
    const config: ProjectConfig = {
      name: 'demo',
      dialect: 'POSTGRESQL',
      seed: 1,
      defaultRows: 100,
      edgeCaseRate: 0,
      chunkCommitSize: 1000,
      ddlFiles: [],
      tables: {
        'CORE.LEDGER': {
          mode: 'GENERATE',
          stateAccumulators: [{ name: 'Bal', deltaColumn: 'DELTA', balanceAfterColumn: 'BAL_AFTER', minBalance: 0 }],
          dagEdges: [{ name: 'Deps', sourceColumn: 'SRC_ID', targetColumn: 'TGT_ID' }],
          polymorphicForeignKeys: [
            {
              discriminatorColumn: 'ENTITY_TYPE',
              targetColumn: 'ENTITY_ID',
              targets: { ORDER: { table: 'CORE.ORDERS', column: 'ORDER_ID' } },
            },
          ],
        },
      },
    };
    const summaries = buildRuleSummaries({
      tables: [LEDGER],
      config,
      onConfigChange: vi.fn(),
      onDeleteWithUndo: vi.fn(),
    });
    expect(summaries.map((s) => s.sectionId)).toEqual(['state-accumulators', 'dag-edges', 'polymorphic-fk']);
  });
});
