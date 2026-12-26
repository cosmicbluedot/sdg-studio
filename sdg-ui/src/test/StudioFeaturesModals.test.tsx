import { MantineProvider } from '@mantine/core';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { useState } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api';
import { CopyMaskStep3DryRun } from '../components/copyMask/CopyMaskStep3DryRun';
import { TargetSchemaProvisionModal } from '../components/modals/TargetSchemaProvisionModal';
import { ViewSynthesisModal } from '../components/modals/ViewSynthesisModal';
import { LivePreviewDrawer } from '../components/preview/LivePreviewDrawer';
import { RunLauncherCard } from '../components/runs/RunLauncherCard';
import type {
  DataSourceConfig,
  ExportFormat,
  JdbcTargetSpec,
  LivePreviewResult,
  ProjectConfig,
  ProvisionPlan,
  TableDef,
  ViewAnalyzeResponse,
} from '../types';

const CONFIG: ProjectConfig = {
  name: 'shop',
  dialect: 'POSTGRESQL',
  locale: 'en-US',
  seed: 42,
  defaultRows: 100,
  edgeCaseRate: 0.05,
  chunkCommitSize: 1000,
  ddlFiles: ['shop.sql'],
  tables: {},
};

const DATA_SOURCES: DataSourceConfig[] = [
  { id: 'pg', name: 'Core PG', dialect: 'POSTGRESQL', ddlFiles: [], jdbcUrl: 'jdbc:postgresql://qa:5432/shop_qa' },
];

const TABLES: TableDef[] = [
  {
    id: { dataSource: null, schema: 'CORE', name: 'CUSTOMERS' },
    columns: [
      {
        name: 'ID',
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
        name: 'TIER',
        rawSqlType: 'VARCHAR',
        logicalType: 'VARCHAR',
        length: 30,
        precision: null,
        scale: null,
        nullable: false,
        defaultExpression: null,
        identity: false,
        computed: false,
        temporal: false,
      },
    ],
    primaryKeyColumns: ['ID'],
    foreignKeys: [],
    checkConstraints: [],
  },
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
        name: 'AMOUNT',
        rawSqlType: 'DECIMAL',
        logicalType: 'DECIMAL',
        length: null,
        precision: 10,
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
        name: 'FK_ORD_CUST',
        sourceTable: { dataSource: null, schema: 'CORE', name: 'ORDERS' },
        sourceColumns: ['CUSTOMER_ID'],
        targetTable: { dataSource: null, schema: 'CORE', name: 'CUSTOMERS' },
        targetColumns: ['ID'],
        logical: false,
      },
    ],
    checkConstraints: [],
  },
];

describe('LivePreviewDrawer', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('renders unsaved draft preview, sticky accessible table, focus toggle, seed shuffle, dock toggle, and warnings', async () => {
    const samplePreview: LivePreviewResult = {
      seed: 42,
      durationMs: 24,
      timedOut: true,
      warnings: ['EXISTING_DB table CORE.CUSTOMERS simulated in memory'],
      totalInvariantsChecked: 2,
      totalInvariantViolations: 0,
      assertions: [
        { name: 'Min order amount', table: 'CORE.ORDERS', column: 'AMOUNT', passed: true, detail: 'All >= 10' },
      ],
      tables: [
        {
          table: 'CORE.CUSTOMERS',
          mode: 'GENERATE',
          columns: ['ID', 'EMAIL'],
          columnHighlights: [
            {
              column: 'ID',
              generatorType: 'AUTO',
              foreignKey: false,
              primaryKey: true,
              hasMask: false,
              hasCheckConstraint: false,
            },
            {
              column: 'EMAIL',
              generatorType: 'FAKER',
              foreignKey: false,
              primaryKey: false,
              hasMask: true,
              hasCheckConstraint: false,
            },
          ],
          rows: [{ ID: 1, EMAIL: 'alice@example.test' }],
          totalGenerated: 1,
          truncated: false,
        },
        {
          table: 'CORE.ORDERS',
          mode: 'GENERATE',
          columns: ['ORDER_ID', 'CUSTOMER_ID', 'NOTES'],
          columnHighlights: [
            {
              column: 'ORDER_ID',
              generatorType: 'SEQUENCE',
              foreignKey: false,
              primaryKey: true,
              hasMask: false,
              hasCheckConstraint: false,
            },
            {
              column: 'CUSTOMER_ID',
              generatorType: 'AUTO',
              foreignKey: true,
              primaryKey: false,
              hasMask: false,
              hasCheckConstraint: false,
            },
            {
              column: 'NOTES',
              generatorType: 'FAKER',
              foreignKey: false,
              primaryKey: false,
              hasMask: false,
              hasCheckConstraint: false,
            },
          ],
          rows: [
            {
              ORDER_ID: 101,
              CUSTOMER_ID: 1,
              NOTES: 'This is a very long synthetic note string that exceeds forty-four characters cleanly',
            },
            { ORDER_ID: 102, CUSTOMER_ID: 1, NOTES: null },
          ],
          totalGenerated: 2,
          truncated: false,
        },
      ],
    };

    const previewSpy = vi.spyOn(api, 'livePreview').mockResolvedValue(samplePreview);

    render(
      <MantineProvider env="test">
        <LivePreviewDrawer
          opened
          workspace="shop"
          config={CONFIG}
          isConfigDirty
          focusTable="CORE.ORDERS"
          onClose={vi.fn()}
        />
      </MantineProvider>
    );

    await waitFor(() =>
      expect(previewSpy).toHaveBeenCalledWith(
        'shop',
        expect.objectContaining({ focusTable: 'CORE.ORDERS', rows: 25, seed: 42 }),
        expect.any(AbortSignal)
      )
    );

    expect(await screen.findByText('Unsaved draft')).toBeVisible();
    expect(screen.getByText('24 ms')).toBeVisible();
    expect(screen.getByText(/2 invariants · 0 violations/i)).toBeVisible();
    expect(screen.getByText(/EXISTING_DB table CORE\.CUSTOMERS/i)).toBeVisible();
    expect(screen.getByText(/Preview hit the bounded in-memory timeout/i)).toBeVisible();

    // Focused table CORE.ORDERS should be pinned first with accessible scrollable region & sticky headers
    const region = screen.getByRole('region', { name: 'Live preview rows for CORE.ORDERS' });
    expect(region).toHaveAttribute('tabindex', '0');
    expect(within(region).getByText('PK')).toBeVisible();
    expect(within(region).getByText('FK')).toBeVisible();
    expect(within(region).getByText('SEQUENCE')).toBeVisible();
    expect(within(region).getByText('NULL')).toBeVisible();
    expect(screen.getByRole('button', { name: 'Copy JSON' })).toBeVisible();
    expect(screen.getByRole('button', { name: 'Copy CSV' })).toBeVisible();

    // Switch tab to CORE.CUSTOMERS to verify MASKED highlight badge
    fireEvent.click(screen.getByRole('tab', { name: /CORE\.CUSTOMERS/i }));
    expect(await screen.findByText('MASKED')).toBeVisible();

    // Switch to Parent -> Child Flow layout to view stacked topological tables
    fireEvent.click(screen.getByText('Parent → Child Flow'));
    expect(screen.getByText(/Topological Parent → Child insert order/i)).toBeVisible();
    expect(screen.getByRole('region', { name: 'Parent-to-child preview rows for CORE.CUSTOMERS' })).toBeVisible();
    expect(screen.getByRole('region', { name: 'Parent-to-child preview rows for CORE.ORDERS' })).toBeVisible();
    fireEvent.click(screen.getByText('Tabs'));

    // Toggle scope to All Project Tables
    fireEvent.click(screen.getByText('All Project Tables'));
    await waitFor(() =>
      expect(previewSpy).toHaveBeenLastCalledWith(
        'shop',
        expect.objectContaining({ focusTable: null }),
        expect.any(AbortSignal)
      )
    );

    // Shuffle seed
    fireEvent.click(screen.getByRole('button', { name: 'Shuffle seed' }));
    await waitFor(() => expect(previewSpy).toHaveBeenCalledTimes(3));

    // Surface API error cleanly
    previewSpy.mockRejectedValueOnce(new Error('Preview engine failed'));
    fireEvent.click(screen.getByRole('button', { name: 'Refresh' }));
    expect(await screen.findByText('Preview engine failed')).toBeVisible();
  });

  it('launches in Parent -> Child Flow pre-scoped to a Run Custom Slice launchContext', async () => {
    const previewSpy = vi.spyOn(api, 'livePreview').mockResolvedValue({
      seed: 99,
      durationMs: 12,
      timedOut: false,
      warnings: [],
      totalInvariantsChecked: 1,
      totalInvariantViolations: 0,
      assertions: [],
      tables: [
        {
          table: 'CORE.CUSTOMERS',
          mode: 'GENERATE',
          columns: ['ID'],
          columnHighlights: [],
          rows: [{ ID: 1 }],
          totalGenerated: 1,
          truncated: false,
        },
        {
          table: 'CORE.ORDERS',
          mode: 'GENERATE',
          columns: ['ORDER_ID'],
          columnHighlights: [],
          rows: [{ ORDER_ID: 10 }],
          totalGenerated: 1,
          truncated: false,
        },
      ],
    });

    render(
      <MantineProvider env="test">
        <LivePreviewDrawer
          opened
          workspace="shop"
          config={CONFIG}
          isConfigDirty={false}
          focusTable={null}
          launchContext={{
            subsetTables: ['CORE.ORDERS'],
            includeChildTables: true,
            seed: 99,
            layout: 'flow',
            scopeLabel: 'Custom Slice (1 table)',
          }}
          onClose={vi.fn()}
        />
      </MantineProvider>
    );

    await waitFor(() =>
      expect(previewSpy).toHaveBeenCalledWith(
        'shop',
        expect.objectContaining({
          subsetTables: ['CORE.ORDERS'],
          includeChildTables: true,
          seed: 99,
          focusTable: null,
        }),
        expect.any(AbortSignal)
      )
    );
    expect(await screen.findByText(/Topological Parent → Child insert order/i)).toBeVisible();
    expect(screen.getByRole('region', { name: 'Parent-to-child preview rows for CORE.CUSTOMERS' })).toBeVisible();
    expect(screen.getByRole('region', { name: 'Parent-to-child preview rows for CORE.ORDERS' })).toBeVisible();
  });

  it('supports clickable violation & FK-lineage debugger, Jump to Rule, and Save Slice as Vending Scenario', async () => {
    vi.spyOn(api, 'livePreview').mockResolvedValue({
      seed: 42,
      durationMs: 18,
      timedOut: false,
      warnings: [],
      totalInvariantsChecked: 2,
      totalInvariantViolations: 1,
      assertions: [
        { name: 'Positive amount', table: 'CORE.ORDERS', column: 'AMOUNT', passed: false, detail: 'Row 1 < 0' },
      ],
      violations: [
        {
          table: 'CORE.ORDERS',
          rowIndex: 0,
          column: 'AMOUNT',
          ruleId: 'Positive amount',
          ruleKind: 'ROW_INVARIANT',
          message: 'AMOUNT must be positive',
          fkParentTable: 'CORE.CUSTOMERS',
          fkParentRowIndex: 0,
        },
      ],
      tables: [
        {
          table: 'CORE.CUSTOMERS',
          mode: 'GENERATE',
          columns: ['ID', 'TIER'],
          columnHighlights: [],
          rows: [{ ID: 10, TIER: 'GOLD' }],
          totalGenerated: 1,
          truncated: false,
        },
        {
          table: 'CORE.ORDERS',
          mode: 'GENERATE',
          columns: ['ORDER_ID', 'CUSTOMER_ID', 'AMOUNT'],
          columnHighlights: [],
          rows: [{ ORDER_ID: 101, CUSTOMER_ID: 10, AMOUNT: -5 }],
          totalGenerated: 1,
          truncated: false,
        },
      ],
    });
    const createScenarioSpy = vi.spyOn(api, 'createVendScenario').mockResolvedValue({
      scenario: {
        scenarioId: 'sc-1',
        projectName: 'shop',
        slug: 'bad-order-slice',
        displayName: 'bad-order-slice',
        subsetTables: ['CORE.ORDERS', 'CORE.CUSTOMERS'],
        includeChildren: true,
        rowsPerTable: 25,
        outputFormat: 'JSON',
        seedMode: 'FIXED',
        fixedSeed: 42,
        nextSeedSeq: 1,
        defaultTtlSeconds: 900,
        burnAfterUse: false,
        poolTargetSize: 0,
        autoReplenish: true,
        createdAt: '2026-12-26T00:00:00Z',
        updatedAt: '2026-12-26T00:00:00Z',
      },
      counts: { available: 0, checkedOut: 0, consumed: 0, expiredPendingRollback: 0 },
    });
    const onJumpToRule = vi.fn();

    render(
      <MantineProvider env="test">
        <LivePreviewDrawer
          opened
          workspace="shop"
          config={CONFIG}
          isConfigDirty={false}
          focusTable={null}
          layout="flow"
          onJumpToRule={onJumpToRule}
          onClose={vi.fn()}
        />
      </MantineProvider>
    );

    // Interactive failed invariant + failed assertion buttons
    const failedInvariantBtn = await screen.findByRole('button', { name: /2 invariants · 1 violation/i });
    expect(failedInvariantBtn).toBeVisible();
    expect(screen.getByRole('button', { name: /✗ Positive amount/i })).toBeVisible();

    // Clicking violation spotlights both child row + FK parent row and opens debugger strip
    fireEvent.click(screen.getByRole('button', { name: /CORE\.ORDERS #1\.AMOUNT/i }));
    expect(screen.getByText('AMOUNT must be positive')).toBeVisible();
    expect(screen.getByRole('button', { name: /Parent FK: CORE\.CUSTOMERS #1/i })).toBeVisible();

    const childRegion = screen.getByRole('region', { name: 'Parent-to-child preview rows for CORE.ORDERS' });
    expect(childRegion.querySelector('td[aria-invalid="true"]')).not.toBeNull();
    expect(childRegion.querySelector('tr[data-row-highlighted="true"]')).not.toBeNull();
    const parentRegion = screen.getByRole('region', { name: 'Parent-to-child preview rows for CORE.CUSTOMERS' });
    expect(parentRegion.querySelector('tr[data-row-highlighted="true"]')).not.toBeNull();

    // Jump to Rule
    fireEvent.click(screen.getByRole('button', { name: 'Jump to Rule' }));
    expect(onJumpToRule).toHaveBeenCalledWith(expect.objectContaining({ table: 'CORE.ORDERS', column: 'AMOUNT' }));

    // Save Slice as Vending Scenario
    fireEvent.click(screen.getByRole('button', { name: 'Save Slice as Vending Scenario' }));
    fireEvent.change(screen.getByLabelText('Vending scenario name'), { target: { value: 'bad-order-slice' } });
    fireEvent.click(screen.getByRole('button', { name: 'Save Scenario' }));
    await waitFor(() =>
      expect(createScenarioSpy).toHaveBeenCalledWith(
        'shop',
        expect.objectContaining({
          displayName: 'bad-order-slice',
          subsetTables: ['CORE.ORDERS', 'CORE.CUSTOMERS'],
          fixedSeed: 42,
        })
      )
    );
  });
});

describe('TargetSchemaProvisionModal', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  const missingPlan: ProvisionPlan = {
    dialect: 'POSTGRESQL',
    mode: 'CREATE_MISSING',
    destructive: false,
    deferForeignKeys: true,
    targetDatabaseToken: 'shop_qa',
    tables: [
      {
        table: 'CORE.CUSTOMERS',
        status: 'EXISTS_WITH_DRIFT',
        warnings: ['Column TIER is shorter on target DB'],
        ddlStatements: [],
      },
      {
        table: 'CORE.ORDERS',
        status: 'MISSING',
        warnings: [],
        ddlStatements: ['CREATE TABLE "CORE"."ORDERS" ("ORDER_ID" BIGINT PRIMARY KEY)'],
      },
    ],
    dropStatements: [],
    schemaStatements: ['CREATE SCHEMA IF NOT EXISTS "CORE"'],
    createTableStatements: ['CREATE TABLE "CORE"."ORDERS" ("ORDER_ID" BIGINT PRIMARY KEY)'],
    foreignKeyStatements: [
      'ALTER TABLE "CORE"."ORDERS" ADD CONSTRAINT "FK_ORD_CUST" FOREIGN KEY ("CUSTOMER_ID") REFERENCES "CORE"."CUSTOMERS" ("ID")',
    ],
    warnings: [],
  };

  const compatiblePlan: ProvisionPlan = {
    ...missingPlan,
    tables: [
      { table: 'CORE.CUSTOMERS', status: 'EXISTS_COMPATIBLE', warnings: [], ddlStatements: [] },
      { table: 'CORE.ORDERS', status: 'EXISTS_COMPATIBLE', warnings: [], ddlStatements: [] },
    ],
    schemaStatements: [],
    createTableStatements: [],
    foreignKeyStatements: [],
  };

  it('plans on open, applies safe CREATE_MISSING, refreshes plan, and invokes onProvisioned', async () => {
    const planSpy = vi
      .spyOn(api, 'planTargetSchema')
      .mockResolvedValueOnce(missingPlan)
      .mockResolvedValueOnce(compatiblePlan);
    const applySpy = vi.spyOn(api, 'applyTargetSchema').mockResolvedValue({
      dialect: 'POSTGRESQL',
      mode: 'CREATE_MISSING',
      schemasCreated: 1,
      tablesDropped: 0,
      tablesCreated: 1,
      foreignKeysAdded: 1,
      tablesSkippedExisting: 1,
      executedStatements: ['CREATE TABLE "CORE"."ORDERS" ...'],
      warnings: [],
      durationMs: 37,
    });
    const onProvisioned = vi.fn();

    render(
      <MantineProvider env="test">
        <TargetSchemaProvisionModal
          opened
          onClose={vi.fn()}
          workspace="shop"
          jdbcUrl="jdbc:postgresql://qa:5432/shop_qa"
          username="sdg"
          password="secret"
          dialect="POSTGRESQL"
          canEdit={false}
          onProvisioned={onProvisioned}
        />
      </MantineProvider>
    );

    const dialog = await screen.findByRole('dialog');
    await waitFor(() => expect(planSpy).toHaveBeenCalledTimes(1));

    expect(within(dialog).getByText('Exists · Drift')).toBeVisible();
    expect(within(dialog).getByText(/Column TIER is shorter on target DB/i)).toBeVisible();
    expect(within(dialog).getByText('Missing')).toBeVisible();
    expect(within(dialog).getByText(/1 schemas · 0 drops · 1 tables · 1 foreign keys/i)).toBeVisible();

    // Clean Recreate is disabled for RUNNER/VIEWER (!canEdit)
    const cleanInput = within(dialog).getByDisplayValue('CLEAN_RECREATE');
    expect(cleanInput).toBeDisabled();

    // Toggle SQL visibility
    fireEvent.click(within(dialog).getByRole('button', { name: 'Hide SQL' }));
    expect(within(dialog).getByRole('button', { name: 'Show SQL' })).toBeVisible();

    // Apply safe additive provisioning
    fireEvent.click(within(dialog).getByRole('button', { name: 'Create Missing Tables' }));
    await waitFor(() => expect(applySpy).toHaveBeenCalledTimes(1));
    expect(await within(dialog).findByText(/Target schema provisioned in 37 ms/i)).toBeVisible();
    await waitFor(() => expect(planSpy).toHaveBeenCalledTimes(2));
    expect(within(dialog).getAllByText('Exists · Compatible')).toHaveLength(2);
    expect(onProvisioned).toHaveBeenCalledTimes(1);
  });

  it('enforces destructive CLEAN_RECREATE checkbox + exact target token guard for editors', async () => {
    const recreatePlan: ProvisionPlan = {
      ...missingPlan,
      mode: 'CLEAN_RECREATE',
      destructive: true,
      tables: [
        { table: 'CORE.ORDERS', status: 'WILL_RECREATE', warnings: [], ddlStatements: ['DROP TABLE "CORE"."ORDERS"'] },
      ],
      dropStatements: ['DROP TABLE IF EXISTS "CORE"."ORDERS"'],
    };
    vi.spyOn(api, 'planTargetSchema')
      .mockResolvedValueOnce(missingPlan)
      .mockResolvedValueOnce(recreatePlan)
      .mockResolvedValueOnce(compatiblePlan);
    const applySpy = vi.spyOn(api, 'applyTargetSchema').mockResolvedValue({
      dialect: 'POSTGRESQL',
      mode: 'CLEAN_RECREATE',
      schemasCreated: 0,
      tablesDropped: 1,
      tablesCreated: 1,
      foreignKeysAdded: 1,
      tablesSkippedExisting: 0,
      executedStatements: [],
      warnings: [],
      durationMs: 65,
    });

    render(
      <MantineProvider env="test">
        <TargetSchemaProvisionModal
          opened
          onClose={vi.fn()}
          workspace="shop"
          jdbcUrl="jdbc:postgresql://qa:5432/shop_qa"
          canEdit
        />
      </MantineProvider>
    );

    const dialog = await screen.findByRole('dialog');
    await screen.findByText('Exists · Drift');

    fireEvent.click(within(dialog).getByText('Clean Recreate (Drop + Create)'));
    expect(await within(dialog).findByText('Will Drop & Recreate')).toBeVisible();

    const dropBtn = within(dialog).getByRole('button', { name: 'Drop & Recreate Schema' });
    expect(dropBtn).toBeDisabled();

    // Check box alone is insufficient
    fireEvent.click(within(dialog).getByLabelText(/I understand scoped tables will be dropped and recreated/i));
    expect(dropBtn).toBeDisabled();

    // Wrong token is still disabled
    const tokenInput = within(dialog).getByPlaceholderText('shop_qa');
    fireEvent.change(tokenInput, { target: { value: 'wrong_db' } });
    expect(dropBtn).toBeDisabled();

    // Exact target token enables destructive action
    fireEvent.change(tokenInput, { target: { value: 'shop_qa' } });
    expect(dropBtn).toBeEnabled();

    fireEvent.click(dropBtn);
    const confirmModal = await screen.findByRole('dialog', { name: 'Confirm Destructive Drop & Recreate' });
    fireEvent.click(within(confirmModal).getByRole('button', { name: 'Confirm Drop & Recreate' }));
    await waitFor(() =>
      expect(applySpy).toHaveBeenCalledWith(
        'shop',
        expect.objectContaining({
          mode: 'CLEAN_RECREATE',
          confirmDestructiveRecreate: true,
          confirmTargetToken: 'shop_qa',
        })
      )
    );
  });
});

describe('ViewSynthesisModal', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  const analyzeRes: ViewAnalyzeResponse = {
    viewName: 'v_customers_orders_summary',
    applyMode: 'SAVE_SCENARIO',
    baseTables: ['CORE.ORDERS', 'CORE.CUSTOMERS'],
    requiredParentTables: ['CORE.CUSTOMERS'],
    unmappedTables: [],
    joins: [
      {
        leftTable: 'CORE.ORDERS',
        leftColumn: 'CUSTOMER_ID',
        rightTable: 'CORE.CUSTOMERS',
        rightColumn: 'ID',
        kind: 'INNER',
        rawCondition: 'c.CUSTOMER_ID = p.ID',
      },
    ],
    projections: [],
    predicates: [
      {
        rawSql: "c.STATUS IN ('ACTIVE', 'OPEN')",
        targetTable: 'CORE.ORDERS',
        targetColumn: 'STATUS',
        operator: 'IN',
        literalValues: ['ACTIVE', 'OPEN'],
        rhsTable: null,
        rhsColumn: null,
        status: 'ENFORCED',
        compiledRuleSummary: 'ORDERS.STATUS -> ENUM(ACTIVE, OPEN)',
      },
      {
        rawSql: 'HAVING COUNT(*) >= 2',
        targetTable: 'CORE.ORDERS',
        targetColumn: null,
        operator: 'HAVING',
        literalValues: ['2'],
        rhsTable: null,
        rhsColumn: null,
        status: 'APPROXIMATED',
        compiledRuleSummary: 'minPerParent >= 2',
      },
      {
        rawSql: 'LOWER(c.STATUS) LIKE "%vip%"',
        targetTable: 'CORE.ORDERS',
        targetColumn: 'STATUS',
        operator: 'LIKE',
        literalValues: [],
        rhsTable: null,
        rhsColumn: null,
        status: 'UNSUPPORTED_MANUAL',
        compiledRuleSummary: '',
      },
    ],
    groupByColumns: [],
    warnings: ['1 predicate requires manual review'],
    validationIssues: ['Check custom LIKE expression'],
    appliedRuleSummaries: ['Scenario vip_orders added to CORE.ORDERS'],
    compiledConfig: { ...CONFIG, seed: 42 },
    previewColumns: ['ID', 'STATUS', 'AMOUNT'],
    previewViewRows: [{ ID: 1, STATUS: 'ACTIVE', AMOUNT: 120.5 }],
    matchedRows: 18,
    evaluatedRows: 20,
    previewBaseTableRows: {
      'CORE.ORDERS': [{ ORDER_ID: 10, STATUS: 'ACTIVE', AMOUNT: 120.5 }],
      'CORE.CUSTOMERS': [{ ID: 1, TIER: 'VIP' }],
    },
  };

  it('loads sample view, imports live view, analyzes predicates/preview tabs, and applies scenario to draft', async () => {
    const introspectSpy = vi.spyOn(api, 'introspectLiveViews').mockResolvedValue({
      views: [
        {
          schema: 'core',
          name: 'v_vip_orders',
          qualifiedName: 'core.v_vip_orders',
          definitionSql: "SELECT o.ORDER_ID, o.STATUS FROM CORE.ORDERS o WHERE o.STATUS = 'ACTIVE'",
        },
      ],
      warnings: [],
    });
    const analyzeSpy = vi.spyOn(api, 'analyzeSqlView').mockResolvedValue(analyzeRes);
    const onApplyDraft = vi.fn();
    const onClose = vi.fn();

    render(
      <MantineProvider env="test">
        <ViewSynthesisModal
          opened
          workspace="shop"
          tables={TABLES}
          dataSources={DATA_SOURCES}
          config={CONFIG}
          canEdit
          onApplyDraft={onApplyDraft}
          onClose={onClose}
        />
      </MantineProvider>
    );

    const dialog = await screen.findByRole('dialog');

    // 1-click sample view tailored to FK pair
    fireEvent.click(within(dialog).getByRole('button', { name: 'Load Sample View' }));
    const sqlBox = within(dialog).getByLabelText('SQL View Definition') as HTMLTextAreaElement;
    expect(sqlBox.value).toContain('JOIN CORE.CUSTOMERS p ON c.CUSTOMER_ID = p.ID');

    // Switch to Live DB view importer -> hides the SQL textarea until a discovered view is selected
    fireEvent.click(within(dialog).getByText('Import View from Live DB'));
    expect(within(dialog).queryByLabelText('SQL View Definition')).not.toBeInTheDocument();
    fireEvent.click(within(dialog).getByRole('button', { name: 'Fetch Views' }));
    await waitFor(() => expect(introspectSpy).toHaveBeenCalledTimes(1));
    fireEvent.click(await within(dialog).findByRole('button', { name: /Use view core\.v_vip_orders/i }));
    expect(within(dialog).getByText('Selected View')).toBeVisible();
    expect(within(dialog).getByText(/CREATE VIEW core\.v_vip_orders AS/i)).toBeVisible();

    // Edit SQL manually switches cleanly back to Paste SQL Definition with the imported view loaded
    fireEvent.click(within(dialog).getByRole('button', { name: 'Edit SQL manually' }));
    expect((within(dialog).getByLabelText('SQL View Definition') as HTMLTextAreaElement).value).toContain(
      'CREATE VIEW core.v_vip_orders AS'
    );

    // Switch to Save as Named Scenario mode
    fireEvent.click(within(dialog).getByText('Save as Named Scenario'));
    fireEvent.change(within(dialog).getByLabelText('Scenario Name'), { target: { value: 'vip_orders' } });

    // Analyze & simulate preview
    fireEvent.click(within(dialog).getByRole('button', { name: /Analyze & Simulate Preview/i }));
    await waitFor(() =>
      expect(analyzeSpy).toHaveBeenCalledWith(
        'shop',
        expect.objectContaining({ applyMode: 'SAVE_SCENARIO', scenarioName: 'vip_orders' }),
        expect.any(AbortSignal)
      )
    );

    expect(await within(dialog).findByText(/18 \/ 20 rows match view filters/i)).toBeVisible();
    expect(within(dialog).getByText(/\+1 FK parent auto-included/i)).toBeVisible();
    expect(within(dialog).getAllByText('ENFORCED').length).toBeGreaterThanOrEqual(2);
    expect(within(dialog).getByText('APPROXIMATED')).toBeVisible();
    expect(within(dialog).getByText('UNSUPPORTED_MANUAL')).toBeVisible();
    const projectedRegion = within(dialog).getByRole('region', {
      name: 'Projected view preview rows for v_customers_orders_summary',
    });
    expect(within(projectedRegion).getByText('120.5')).toBeVisible();

    // Inspect Base Tables Sample and Compiled Rules Summary tabs
    fireEvent.click(within(dialog).getByRole('tab', { name: /Base Tables Sample/i }));
    const baseRegion = within(dialog).getByRole('region', { name: 'Base table preview rows for CORE.ORDERS' });
    expect(within(baseRegion).getByText('ORDER_ID')).toBeVisible();

    fireEvent.click(within(dialog).getByRole('tab', { name: /Compiled Rules Summary/i }));
    expect(await within(dialog).findByText(/Scenario vip_orders added to CORE\.ORDERS/i)).toBeVisible();
    expect(within(dialog).getByText(/Check custom LIKE expression/i)).toBeVisible();

    // Apply to draft
    fireEvent.click(within(dialog).getByRole('button', { name: 'Save Scenario to Draft' }));
    expect(onApplyDraft).toHaveBeenCalledWith(analyzeRes.compiledConfig, expect.stringContaining('Saved scenario'));
    expect(onClose).toHaveBeenCalledTimes(1);
  });
});

describe('Direct JDBC and Copy & Mask Target Schema Integrations', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('toggles provisionMissingTables and opens lazy TargetSchemaProvisionModal from RunLauncherCard', async () => {
    const planSpy = vi.spyOn(api, 'planTargetSchema').mockResolvedValue({
      dialect: 'POSTGRESQL',
      mode: 'CREATE_MISSING',
      destructive: false,
      deferForeignKeys: true,
      targetDatabaseToken: 'shop_qa',
      tables: [{ table: 'CORE.ORDERS', status: 'MISSING', warnings: [], ddlStatements: ['CREATE TABLE t (id INT)'] }],
      dropStatements: [],
      schemaStatements: [],
      createTableStatements: ['CREATE TABLE t (id INT)'],
      foreignKeyStatements: [],
      warnings: [],
    });

    function Harness() {
      const [formats, setFormats] = useState<ExportFormat[]>(['JDBC']);
      const [targets, setTargets] = useState<Record<string, JdbcTargetSpec>>({
        pg: {
          jdbcUrl: 'jdbc:postgresql://qa:5432/shop_qa',
          username: 'sdg',
          password: 'pw',
          loadMode: 'APPEND',
          allowProdOverride: false,
          provisionMissingTables: false,
        },
      });
      return (
        <MantineProvider env="test">
          <RunLauncherCard
            workspace="shop"
            tables={TABLES}
            projectScope={{ hasScope: false, coreIds: new Set(), fkDepIds: new Set(), corePlusFkIds: new Set() }}
            canRun
            canEdit
            hasBlockingErrors={false}
            hasUnsavedChanges={false}
            validationIssues={[]}
            formats={formats}
            onFormatsChange={setFormats}
            generateBulkScripts={false}
            onGenerateBulkScriptsChange={vi.fn()}
            seedOverride={42}
            onSeedOverrideChange={vi.fn()}
            scopeMode="all"
            onScopeModeChange={vi.fn()}
            subsetTables={[]}
            onSubsetTablesChange={vi.fn()}
            includeChildTables={false}
            onIncludeChildTablesChange={vi.fn()}
            effectiveSources={DATA_SOURCES}
            targets={targets}
            onUpdateTarget={(id, p) => setTargets((prev) => ({ ...prev, [id]: { ...prev[id], ...p } }))}
            onApplyFirstCredentialsToAll={vi.fn()}
            testResults={{}}
            testingDs={null}
            onTestTarget={vi.fn()}
            launching={false}
            onStartRun={vi.fn()}
          />
        </MantineProvider>
      );
    }

    render(<Harness />);
    const checkbox = screen.getByLabelText('Auto-create missing target tables before load') as HTMLInputElement;
    expect(checkbox.checked).toBe(false);
    fireEvent.click(checkbox);
    expect(checkbox.checked).toBe(true);

    fireEvent.click(screen.getByRole('button', { name: 'Provision Schema' }));
    const dialog = await screen.findByRole('dialog');
    await waitFor(() => expect(planSpy).toHaveBeenCalledTimes(1));
    expect(within(dialog).getByText('Target Schema DDL Provisioning')).toBeVisible();
  });

  it('shows actionable missing-target-table alert and provision buttons in CopyMaskStep3DryRun', () => {
    const onOpenProvision = vi.fn();
    render(
      <MantineProvider env="test">
        <CopyMaskStep3DryRun
          sourceUrl="jdbc:postgresql://src:5432/app"
          targetUrl="jdbc:postgresql://qa:5432/app"
          previewLoading={false}
          previewData={{
            fkMode: 'FK_COHERENT',
            targetChecked: true,
            zeroPiiLeakVerified: true,
            plannedFkStatements: [],
            tables: [
              {
                table: 'CORE.ORDERS',
                columns: ['ORDER_ID'],
                maskedColumns: [],
                maskedRows: [{ ORDER_ID: 1 }],
                sourcePreviewed: 1,
                piiLeaksDetected: 0,
                targetTableExists: false,
                targetWarnings: [],
              },
            ],
          }}
          onRunPreview={vi.fn()}
          onOpenProvisionModal={onOpenProvision}
          onBack={vi.fn()}
          onNext={vi.fn()}
        />
      </MantineProvider>
    );

    expect(screen.getByText('1 table missing on Target DB')).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: 'Provision Target Schema' }));
    fireEvent.click(screen.getByRole('button', { name: /Inspect & Provision Target Schema/i }));
    expect(onOpenProvision).toHaveBeenCalledTimes(2);
  });
});
