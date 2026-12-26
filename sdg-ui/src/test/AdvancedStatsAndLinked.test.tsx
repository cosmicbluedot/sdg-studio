import { MantineProvider } from '@mantine/core';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { useState } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api';
import {
  CategoricalDependenciesEditor,
  NullGroupsEditor,
  TimeSeriesDriftsEditor,
} from '../components/AdvancedStatsRulesEditors';
import { LinkedColumnsEditor } from '../components/LinkedColumnsEditor';
import type { TableConfig, TableDef } from '../types';

const CUSTOMERS: TableDef = {
  id: { dataSource: null, schema: 'CORE', name: 'CUSTOMERS' },
  columns: [
    {
      name: 'CUSTOMER_ID',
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
      name: 'CREDIT_SCORE',
      rawSqlType: 'INTEGER',
      logicalType: 'INTEGER',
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
      name: 'COUNTRY',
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
  primaryKeyColumns: ['CUSTOMER_ID'],
  foreignKeys: [],
  checkConstraints: [],
};

const ORDERS: TableDef = {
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
      name: 'AMOUNT',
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
      name: 'DISCOUNT',
      rawSqlType: 'DECIMAL',
      logicalType: 'DECIMAL',
      length: null,
      precision: 12,
      scale: 2,
      nullable: true,
      defaultExpression: null,
      identity: false,
      computed: false,
      temporal: false,
    },
    {
      name: 'SHIP_ADDR',
      rawSqlType: 'VARCHAR',
      logicalType: 'VARCHAR',
      length: 100,
      precision: null,
      scale: null,
      nullable: true,
      defaultExpression: null,
      identity: false,
      computed: false,
      temporal: false,
    },
    {
      name: 'SHIP_DATE',
      rawSqlType: 'DATE',
      logicalType: 'DATE',
      length: null,
      precision: null,
      scale: null,
      nullable: true,
      defaultExpression: null,
      identity: false,
      computed: false,
      temporal: false,
    },
    {
      name: 'STATUS',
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
    {
      name: 'BILLING_CYCLE',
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
  foreignKeys: [
    {
      name: 'FK_ORD_CUST',
      sourceTable: { dataSource: null, schema: 'CORE', name: 'ORDERS' },
      sourceColumns: ['CUSTOMER_ID'],
      targetTable: { dataSource: null, schema: 'CORE', name: 'CUSTOMERS' },
      targetColumns: ['CUSTOMER_ID'],
      logical: false,
    },
  ],
  checkConstraints: [],
};

describe('AdvancedStatsRulesEditors & LinkedColumnsEditor', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('adds, edits, and deletes Blank-Together NullGroups', () => {
    function Harness() {
      const [cfg, setCfg] = useState<TableConfig>({
        mode: 'GENERATE',
        columns: {},
        nullGroups: [
          {
            name: 'Unshipped',
            columns: ['SHIP_ADDR', 'SHIP_DATE'],
            when: "#row['STATUS'] == 'PENDING'",
            nullRate: 1,
            inverseWhenFalse: true,
          },
        ],
      });
      return (
        <MantineProvider env="test">
          <NullGroupsEditor
            table={ORDERS}
            tableConfig={cfg}
            canEdit
            onUpdate={(nullGroups) => setCfg((c) => ({ ...c, nullGroups }))}
          />
        </MantineProvider>
      );
    }

    render(<Harness />);
    expect(screen.getByText('Unshipped')).toBeVisible();

    // Edit existing group
    fireEvent.click(screen.getByRole('button', { name: 'Edit blank-together group' }));
    expect(screen.getByText('Editing Group #1')).toBeVisible();
    fireEvent.change(screen.getByLabelText('Rule Name'), { target: { value: 'Pending Shipping' } });
    fireEvent.click(screen.getByLabelText(/Require all filled/i));
    fireEvent.click(screen.getByRole('button', { name: 'Update Group' }));
    expect(screen.getByText('Pending Shipping')).toBeVisible();

    // Delete group
    fireEvent.click(screen.getByRole('button', { name: 'Delete blank-together group' }));
    expect(screen.queryByText('Pending Shipping')).not.toBeInTheDocument();
  });

  it('adds, edits, and deletes TimeSeriesDrifts rules', () => {
    vi.spyOn(api, 'previewDrift').mockResolvedValue({
      min: 0,
      max: 1000,
      start: 100,
      paths: [[100, 105, 110]],
    });

    function Harness() {
      const [cfg, setCfg] = useState<TableConfig>({
        mode: 'GENERATE',
        columns: {},
        timeSeriesDrifts: [
          {
            name: 'Monthly Amount',
            column: 'AMOUNT',
            partitionBy: 'CUSTOMER_ID',
            autocorrelation: 0.9,
            driftPerStep: 5,
            driftPctPerStep: 0.02,
            shockStdDev: 10,
            initialValue: 100,
          },
        ],
      });
      return (
        <MantineProvider env="test">
          <TimeSeriesDriftsEditor
            table={ORDERS}
            allTables={[CUSTOMERS, ORDERS]}
            tableConfig={cfg}
            canEdit
            onUpdate={(timeSeriesDrifts) => setCfg((c) => ({ ...c, timeSeriesDrifts }))}
          />
        </MantineProvider>
      );
    }

    render(<Harness />);
    expect(screen.getByText('Monthly Amount')).toBeVisible();
    expect(screen.getByText('AR(1) φ=0.90')).toBeVisible();

    // Edit and update
    fireEvent.click(screen.getByRole('button', { name: 'Edit drift rule' }));
    fireEvent.change(screen.getByLabelText('Rule Name'), { target: { value: 'MRR Drift' } });
    fireEvent.change(screen.getByLabelText(/Or Starting Formula/i), { target: { value: "#parent['CREDIT_SCORE']" } });
    fireEvent.click(screen.getByRole('button', { name: 'Update Drift' }));
    expect(screen.getByText('MRR Drift')).toBeVisible();

    // Delete
    fireEvent.click(screen.getByRole('button', { name: 'Delete drift rule' }));
    expect(screen.queryByText('MRR Drift')).not.toBeInTheDocument();
  });

  it('adds, edits, and deletes CategoricalDependencies (CPT) rules', () => {
    function Harness() {
      const [cfg, setCfg] = useState<TableConfig>({
        mode: 'GENERATE',
        columns: {},
        categoricalDependencies: [
          {
            name: 'Country Billing',
            givenColumns: ['parent.COUNTRY'],
            targetColumn: 'BILLING_CYCLE',
            distributions: {
              US: [
                { value: 'ANNUAL', weight: 80 },
                { value: 'MONTHLY', weight: 20 },
              ],
            },
          },
        ],
      });
      return (
        <MantineProvider env="test">
          <CategoricalDependenciesEditor
            table={ORDERS}
            allTables={[CUSTOMERS, ORDERS]}
            tableConfig={cfg}
            canEdit
            onUpdate={(categoricalDependencies) => setCfg((c) => ({ ...c, categoricalDependencies }))}
          />
        </MantineProvider>
      );
    }

    render(<Harness />);
    expect(screen.getByText('Country Billing')).toBeVisible();

    // Edit existing CPT
    fireEvent.click(screen.getByRole('button', { name: 'Edit conditional category' }));
    fireEvent.click(screen.getByRole('button', { name: /Add Case Row/i }));
    const keyInputs = screen.getAllByPlaceholderText(/\*/);
    fireEvent.change(keyInputs[keyInputs.length - 1], { target: { value: '*' } });
    const wtInputs = screen.getAllByPlaceholderText('ANNUAL:90, MONTHLY:10');
    fireEvent.change(wtInputs[wtInputs.length - 1], { target: { value: 'MONTHLY:70, QUARTERLY' } });
    fireEvent.click(screen.getByRole('button', { name: 'Update Rule' }));
    expect(screen.getByText('2 cases')).toBeVisible();

    // Delete CPT
    fireEvent.click(screen.getByRole('button', { name: 'Delete conditional category' }));
    expect(screen.queryByText('Country Billing')).not.toBeInTheDocument();
  });

  it('edits LinkedColumnsEditor groups, pairs, Student-t tails, and repairs correlation matrices', async () => {
    vi.spyOn(api, 'previewScatter').mockResolvedValue({
      points: [{ x: 1, y: 2 }],
      targetR: 0.7,
      observedR: 0.65,
    });
    const repairSpy = vi
      .spyOn(api, 'repairCorrelationMatrix')
      .mockResolvedValueOnce({
        wasModified: true,
        maxDelta: 0.08,
        correlations: [
          { columnA: 'AMOUNT', columnB: 'DISCOUNT', r: 0.6 },
          { columnA: 'AMOUNT', columnB: 'parent.CREDIT_SCORE', r: 0.5 },
        ],
      })
      .mockResolvedValueOnce({ wasModified: false, maxDelta: 0, correlations: [] });

    function Harness() {
      const [cfg, setCfg] = useState<TableConfig>({
        mode: 'GENERATE',
        columns: {},
        linkedColumns: [
          {
            name: 'Order & Credit',
            columns: ['AMOUNT', 'DISCOUNT'],
            parentColumns: ['parent.CREDIT_SCORE'],
            correlations: [
              { columnA: 'AMOUNT', columnB: 'DISCOUNT', r: 0.85 },
              { columnA: 'AMOUNT', columnB: 'parent.CREDIT_SCORE', r: -0.75 },
            ],
            withinParentConsistency: 0.4,
            tailDegreesOfFreedom: 3,
            autoRepairMatrix: true,
          },
        ],
      });
      return (
        <MantineProvider env="test">
          <LinkedColumnsEditor
            table={ORDERS}
            allTables={[CUSTOMERS, ORDERS]}
            tableConfig={cfg}
            canEdit
            onUpdate={(linkedColumns) => setCfg((c) => ({ ...c, linkedColumns }))}
          />
        </MantineProvider>
      );
    }

    render(<Harness />);
    expect(screen.getByText('Order & Credit')).toBeVisible();
    expect(screen.getByText('Repeat consistency 40%')).toBeVisible();
    expect(screen.getByText('Crash Tails (Student-t df=3)')).toBeVisible();

    // Edit existing group to expose 3-var repair button
    fireEvent.click(screen.getByRole('button', { name: 'Edit linked columns' }));
    fireEvent.click(screen.getByRole('button', { name: /Check & Repair Matrix/i }));
    await waitFor(() => expect(repairSpy).toHaveBeenCalledTimes(1));

    // Second repair call returns already valid
    fireEvent.click(screen.getByRole('button', { name: /Check & Repair Matrix/i }));
    await waitFor(() => expect(repairSpy).toHaveBeenCalledTimes(2));

    // Remove a pair, update group, then delete group
    fireEvent.click(screen.getAllByRole('button', { name: 'Remove correlation pair' })[0]);
    fireEvent.click(screen.getByLabelText(/Auto-adjust conflicting/i));
    fireEvent.click(screen.getByRole('button', { name: 'Update Group' }));
    fireEvent.click(screen.getByRole('button', { name: 'Delete linked columns' }));
    expect(screen.queryByText('Order & Credit')).not.toBeInTheDocument();
  });
});
