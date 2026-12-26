import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
  buildCopyMaskCliSnippet,
  credStorageKey,
  guessDefaultMaskStrategy,
  isFpeStrategy,
  loadSessionCreds,
  type SessionCreds,
  saveSessionCreds,
} from '../components/copyMask/copyMaskConstants';
import { buildRuleSummaries, resolveTableConfigKey } from '../components/rules/ruleOverviewSummaries';
import { applyWizardRuleToConfig, type WizardFormValues } from '../components/rules/ruleWizardBuilders';
import {
  computeSuggestedCrossMappings,
  dataSourceColor,
  getTableRowSummary,
  getTableRuleBadges,
  summarizeJdbcUrl,
} from '../components/sources/sourceHelpers';
import { summarizeColumnRule } from '../components/tables/columnRuleSummary';
import {
  buildColumnCheckConfig,
  buildCorrelatedColMap,
  buildRowStrategyPatch,
  filterTableColumns,
  getCardinalityDistributionPatch,
  getChildTables,
  getParentTableOptions,
  getRowCountDriver,
  isEditableInputTarget,
  previewDynamicDate,
  resolveColumnKeyboardAction,
  resolveTableConfig,
  summarizeActiveBusinessRules,
  withTableConfigPatch,
} from '../components/tables/datePreview';
import {
  buildVendingSnippets,
  EMPTY_VEND_SCENARIO_FORM,
  formatOutputPreview,
  leaseStatusColor,
  summarizeRowCounts,
} from '../components/vending/vendingHelpers';
import {
  type ColumnDef,
  type DataSourceConfig,
  formatBytes,
  formatDialectLabel,
  formatDurationBoth,
  formatDurationSeconds,
  formatSqlTableName,
  formatTableId,
  type MaskingConfig,
  type ProjectConfig,
  resolveProjectScope,
  type TableConfig,
  type TableDef,
} from '../types';

function makeCol(
  name: string,
  logicalType: ColumnDef['logicalType'] = 'VARCHAR',
  extra: Partial<ColumnDef> = {}
): ColumnDef {
  return {
    name,
    rawSqlType: logicalType,
    logicalType,
    length: logicalType === 'VARCHAR' ? 64 : null,
    precision: null,
    scale: null,
    nullable: true,
    defaultExpression: null,
    identity: false,
    computed: false,
    temporal: false,
    ...extra,
  };
}

const PARENT_TABLE: TableDef = {
  id: { dataSource: 'pg', schema: 'CORE', name: 'ACCOUNTS' },
  columns: [
    makeCol('ACCOUNT_ID', 'BIGINT', { nullable: false, identity: true }),
    makeCol('ORG_ID', 'BIGINT', { nullable: false }),
    makeCol('TIER', 'VARCHAR'),
    makeCol('CREATED_AT', 'DATE'),
    makeCol('TOTAL_BUDGET', 'DECIMAL'),
  ],
  primaryKeyColumns: ['ACCOUNT_ID'],
  foreignKeys: [],
  checkConstraints: [],
};

const CHILD_TABLE: TableDef = {
  id: { dataSource: 'pg', schema: 'CORE', name: 'EVENTS' },
  columns: [
    makeCol('EVENT_ID', 'BIGINT', { nullable: false, identity: true }),
    makeCol('ACCOUNT_ID', 'BIGINT', { nullable: false }),
    makeCol('BANK_ACCOUNT_ID', 'BIGINT'),
    makeCol('ORG_ID', 'BIGINT'),
    makeCol('SEQ_NO', 'INTEGER'),
    makeCol('STATUS', 'VARCHAR'),
    makeCol('AMOUNT', 'DECIMAL'),
    makeCol('START_DATE', 'DATE'),
    makeCol('END_DATE', 'DATE'),
    makeCol('CARD_NO', 'VARCHAR'),
    makeCol('IBAN_NO', 'VARCHAR'),
    makeCol('SYS_TS', 'TIMESTAMP', { systemManaged: true }),
  ],
  primaryKeyColumns: ['EVENT_ID'],
  foreignKeys: [
    {
      name: 'FK_EVENTS_ACCOUNT',
      sourceTable: { dataSource: 'pg', schema: 'CORE', name: 'EVENTS' },
      sourceColumns: ['ACCOUNT_ID'],
      targetTable: { dataSource: 'pg', schema: 'CORE', name: 'ACCOUNTS' },
      targetColumns: ['ACCOUNT_ID'],
      logical: false,
    },
    {
      name: 'FK_EVENTS_BANK',
      sourceTable: { dataSource: 'pg', schema: 'CORE', name: 'EVENTS' },
      sourceColumns: ['BANK_ACCOUNT_ID'],
      targetTable: { dataSource: 'pg', schema: 'CORE', name: 'ACCOUNTS' },
      targetColumns: ['ACCOUNT_ID'],
      logical: true,
    },
    {
      name: 'FK_EVENTS_SELF',
      sourceTable: { dataSource: 'pg', schema: 'CORE', name: 'EVENTS' },
      sourceColumns: ['ORG_ID'],
      targetTable: { dataSource: 'pg', schema: 'CORE', name: 'EVENTS' },
      targetColumns: ['EVENT_ID'],
      logical: false,
    },
  ],
  checkConstraints: [
    {
      name: 'ENUM_STATUS',
      expression: "STATUS IN ('OPEN', 'CLOSED')",
      columnName: 'STATUS',
      allowedValues: ['OPEN', 'CLOSED'],
      minValue: null,
      maxValue: null,
    },
    {
      name: 'CK_DATES',
      expression: 'END_DATE >= START_DATE',
      columnName: 'END_DATE',
      allowedValues: [],
      minValue: null,
      maxValue: null,
      comparedColumn: 'START_DATE',
      comparisonOp: '>=',
    },
    {
      name: 'CK_AMT',
      expression: 'AMOUNT BETWEEN 0 AND 9999',
      columnName: 'AMOUNT',
      allowedValues: [],
      minValue: 0,
      maxValue: 9999,
    },
    {
      name: 'CK_TIER',
      expression: "CARD_NO IN ('VISA', 'MC')",
      columnName: 'CARD_NO',
      allowedValues: ['VISA', 'MC'],
      minValue: null,
      maxValue: null,
    },
  ],
};

const BASE_CONFIG: ProjectConfig = {
  name: 'demo',
  dialect: 'POSTGRESQL',
  locale: 'en-US',
  seed: 42,
  defaultRows: 100,
  edgeCaseRate: 0.05,
  chunkCommitSize: 1000,
  ddlFiles: ['schema.sql'],
  tables: {},
};

describe('copyMaskConstants helpers', () => {
  beforeEach(() => {
    window.sessionStorage.clear();
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('identifies FPE strategies and guesses column mask strategies across column types and names', () => {
    expect(isFpeStrategy('FPE_FORMAT')).toBe(true);
    expect(isFpeStrategy('FPE_CREDIT_CARD')).toBe(true);
    expect(isFpeStrategy('FPE_SSN')).toBe(true);
    expect(isFpeStrategy('FPE_IBAN')).toBe(true);
    expect(isFpeStrategy('FPE_INTEGER')).toBe(true);
    expect(isFpeStrategy('EMAIL')).toBe(false);
    expect(isFpeStrategy(null)).toBe(false);

    expect(guessDefaultMaskStrategy({ name: 'dob', logicalType: 'DATE' })).toBe('DATE_SHIFT');
    expect(guessDefaultMaskStrategy({ name: 'created_at', logicalType: 'TIMESTAMP' })).toBe('DATE_SHIFT');
    expect(guessDefaultMaskStrategy({ name: 'salary', logicalType: 'DECIMAL' })).toBe('NUMERIC_NOISE');
    expect(guessDefaultMaskStrategy({ name: 'age', logicalType: 'INTEGER' })).toBe('NUMERIC_NOISE');
    expect(guessDefaultMaskStrategy({ name: 'first_name', logicalType: 'VARCHAR' })).toBe('FIRST_NAME');
    expect(guessDefaultMaskStrategy({ name: 'surname', logicalType: 'VARCHAR' })).toBe('LAST_NAME');
    expect(guessDefaultMaskStrategy({ name: 'customer_name', logicalType: 'VARCHAR' })).toBe('FULL_NAME');
    expect(guessDefaultMaskStrategy({ name: 'work_email', logicalType: 'VARCHAR' })).toBe('EMAIL');
    expect(guessDefaultMaskStrategy({ name: 'mobile_no', logicalType: 'VARCHAR' })).toBe('PHONE');
    expect(guessDefaultMaskStrategy({ name: 'tax_id', logicalType: 'VARCHAR' })).toBe('SSN');
    expect(guessDefaultMaskStrategy({ name: 'street_line1', logicalType: 'VARCHAR' })).toBe('ADDRESS');
    expect(guessDefaultMaskStrategy({ name: 'city', logicalType: 'VARCHAR' })).toBe('CITY');
    expect(guessDefaultMaskStrategy({ name: 'postal_code', logicalType: 'VARCHAR' })).toBe('ZIP');
    expect(guessDefaultMaskStrategy({ name: 'vendor_org', logicalType: 'VARCHAR' })).toBe('COMPANY');
    expect(guessDefaultMaskStrategy({ name: 'credit_card_num', logicalType: 'VARCHAR' })).toBe('CREDIT_CARD');
    expect(guessDefaultMaskStrategy({ name: 'user_comment', logicalType: 'VARCHAR' })).toBe('TEXT_REDACT');
    expect(guessDefaultMaskStrategy({ name: 'misc_code', logicalType: 'VARCHAR' })).toBe('HASH_PRESERVE_FORMAT');
  });

  it('loads, sanitizes legacy plaintext passwords, and saves session creds safely', () => {
    const sources: DataSourceConfig[] = [
      { id: 'pg1', name: 'PG', dialect: 'POSTGRESQL', jdbcUrl: 'jdbc:postgresql://host/db', ddlFiles: [] },
    ];
    const initial = loadSessionCreds('ws1', sources);
    expect(initial.sourceDsId).toBe('pg1');
    expect(initial.sourceUrl).toBe('jdbc:postgresql://host/db');

    // Legacy stored literal passwords get stripped immediately, while secret refs are preserved
    window.sessionStorage.setItem(
      credStorageKey('ws1'),
      JSON.stringify({
        sourceDsId: 'pg1',
        sourceUrl: 'jdbc:postgresql://src/db',
        sourceUser: 'ro',
        sourcePass: 'plaintext-secret',
        sourcePassRef: 'env:SRC_PASS',
        targetUrl: 'jdbc:postgresql://tgt/db',
        targetUser: 'rw',
        targetPass: 'literal',
        targetPassRef: 'vault:tgt/pass',
        targetLoadMode: 'CLEAN_AND_LOAD',
      })
    );
    const loaded = loadSessionCreds('ws1', sources);
    expect(loaded.sourcePass).toBe('env:SRC_PASS');
    expect(loaded.targetPass).toBe('vault:tgt/pass');
    expect(loaded.targetLoadMode).toBe('CLEAN_AND_LOAD');
    const persisted = JSON.parse(window.sessionStorage.getItem(credStorageKey('ws1')) ?? '{}');
    expect(persisted.sourcePass).toBeUndefined();
    expect(persisted.targetPass).toBeUndefined();

    // Saving literal passwords omits them, saving secret refs keeps them as *Ref
    const creds: SessionCreds = {
      sourceDsId: 'pg1',
      sourceUrl: 'jdbc:postgresql://s/db',
      sourceUser: 'u',
      sourcePass: 'raw-pw',
      targetUrl: 'jdbc:postgresql://t/db',
      targetUser: 'tu',
      targetPass: 'file:/run/secrets/db',
      targetLoadMode: 'APPEND',
    };
    saveSessionCreds('ws1', creds);
    const saved = JSON.parse(window.sessionStorage.getItem(credStorageKey('ws1')) ?? '{}');
    expect(saved.sourcePassRef).toBeUndefined();
    expect(saved.targetPassRef).toBe('file:/run/secrets/db');

    // Corrupt JSON falls back cleanly
    window.sessionStorage.setItem(credStorageKey('ws2'), '{bad-json');
    expect(loadSessionCreds('ws2', []).sourceDsId).toBe('default');
  });

  it('builds CLI snippets for subsetting, row counts, multi-DS, and standard table scope', () => {
    const creds: SessionCreds = {
      sourceDsId: 'core',
      sourceUrl: 'jdbc:postgresql://src:5432/app',
      sourceUser: 'ro',
      sourcePass: '',
      targetUrl: 'jdbc:postgresql://qa:5432/app',
      targetUser: 'qa',
      targetPass: '',
      targetLoadMode: 'CLEAN_AND_LOAD',
    };
    const maskingPercent: MaskingConfig = {
      fkMode: 'FK_COHERENT',
      defaultMaxRowsPerTable: 1000,
      batchCommitSize: 500,
      parallelism: 2,
      subset: {
        enabled: true,
        anchorTable: 'CORE.ORDERS',
        mode: 'PERCENT',
        percent: 5,
        whereClause: 'region = "US"',
        fullCopyTables: ['CORE.COUNTRIES'],
        excludedTables: ['CORE.AUDIT_LOG'],
      },
    };
    const snippet1 = buildCopyMaskCliSnippet({
      workspace: 'shop',
      multiDataSource: true,
      creds,
      formats: ['JDBC', 'SQL'],
      effectiveIncludedTables: [],
      masking: maskingPercent,
      config: BASE_CONFIG,
    });
    expect(snippet1).toContain('--source-ds "core"');
    expect(snippet1).toContain('--target-url "jdbc:postgresql://qa:5432/app"');
    expect(snippet1).toContain('--load-mode CLEAN_AND_LOAD');
    expect(snippet1).toContain('--anchor-table "CORE.ORDERS"');
    expect(snippet1).toContain('--subset-percent 5');
    expect(snippet1).toContain('--subset-where "region = \\"US\\""');
    expect(snippet1).toContain('--full-copy-tables "CORE.COUNTRIES"');
    expect(snippet1).toContain('--exclude-tables "CORE.AUDIT_LOG"');

    const snippet2 = buildCopyMaskCliSnippet({
      workspace: 'shop',
      multiDataSource: false,
      creds: { ...creds, sourceUrl: '', targetUrl: '' },
      formats: ['CSV'],
      effectiveIncludedTables: ['CORE.USERS'],
      masking: { subset: { enabled: true, anchorTable: 'CORE.USERS', mode: 'ROW_COUNT', rowCount: 250 } },
      config: BASE_CONFIG,
    });
    expect(snippet2).toContain('--subset-rows 250');
    expect(snippet2).not.toContain('--target-url');

    const snippet3 = buildCopyMaskCliSnippet({
      workspace: 'shop',
      multiDataSource: false,
      creds,
      formats: [],
      effectiveIncludedTables: ['CORE.USERS', 'CORE.ORDERS'],
      masking: {},
      config: BASE_CONFIG,
    });
    expect(snippet3).toContain('--tables "CORE.USERS,CORE.ORDERS"');
    expect(snippet3).toContain('-f SQL');
  });
});

describe('ruleWizardBuilders & ruleOverviewSummaries', () => {
  const baseValues: WizardFormValues = {
    wizardKind: 'cardinality',
    selectedTableKey: 'pg::CORE.EVENTS',
    activeTableDef: CHILD_TABLE,
    drivingParentDef: PARENT_TABLE,
    externalParentFks: CHILD_TABLE.foreignKeys.slice(0, 2),
    autoVerify: true,
    ruleName: '',
    condWhen: "#parent['TIER'] == 'ENT'",
    minCount: 2,
    maxCount: 5,
    seqCol: 'SEQ_NO',
    dateCol: 'START_DATE',
    anchorCol: 'CREATED_AT',
    typeCol: 'STATUS',
    step1Val: 'CREATED',
    step2Val: 'UPDATED',
    step3Val: 'CLOSED',
    splitCol: 'AMOUNT',
    splitTotal: 100,
    splitMode: 'PARTITION',
    multiCols: ['CARD_NO', 'IBAN_NO'],
    xorRequired: true,
    wizSfkFkCol: 'BANK_ACCOUNT_ID',
    wizSfkMatchCol: 'ORG_ID',
    wizSfkLocalCol: 'ORG_ID',
    wizSfkFallback: 'NULL_IF_NULLABLE',
    wizSmInit: 'SUBMITTED',
    wizSmMid: 'IN_REVIEW',
    wizSmAccept: 'APPROVED',
    wizSmReject: 'REJECTED',
    wizNrStartCol: 'START_DATE',
    wizNrEndCol: 'END_DATE',
    wizNrDurMin: 2,
    wizNrDurMax: 7,
    wizNrContiguous: true,
    wizNrMaxConc: 2,
  };

  it('builds config patches and auto-verify invariants for all 8 wizard kinds', () => {
    const card = applyWizardRuleToConfig(BASE_CONFIG, { ...baseValues, wizardKind: 'cardinality' });
    expect(card?.tables?.['pg::CORE.EVENTS'].parentCardinalityRules).toHaveLength(1);
    expect(card?.invariants?.[0].type).toBe('PARENT_CHILD_CARDINALITY');
    expect(card?.invariants?.[0].when).toBe("#row['TIER'] == 'ENT'");

    const life = applyWizardRuleToConfig(BASE_CONFIG, { ...baseValues, wizardKind: 'lifecycle' });
    expect(life?.tables?.['pg::CORE.EVENTS'].lifecycleChain?.steps).toHaveLength(3);
    expect(life?.invariants?.[0].type).toBe('LIFECYCLE_ORDER');

    const lifeMinimal = applyWizardRuleToConfig(BASE_CONFIG, {
      ...baseValues,
      wizardKind: 'lifecycle',
      step2Val: '',
      step3Val: '',
      typeCol: null,
      anchorCol: null,
      autoVerify: false,
    });
    expect(lifeMinimal?.tables?.['pg::CORE.EVENTS'].lifecycleChain?.steps).toHaveLength(1);
    expect(lifeMinimal?.invariants).toBeUndefined();

    const split = applyWizardRuleToConfig(BASE_CONFIG, { ...baseValues, wizardKind: 'split' });
    expect(split?.tables?.['pg::CORE.EVENTS'].siblingSplits?.[0].targetTotal).toBe(100);
    expect(split?.invariants?.[0].type).toBe('SIBLING_SUM');
    const splitBalanced = applyWizardRuleToConfig(BASE_CONFIG, {
      ...baseValues,
      wizardKind: 'split',
      splitMode: 'BALANCED_PAIRS',
    });
    expect(splitBalanced?.invariants).toBeUndefined();
    expect(applyWizardRuleToConfig(BASE_CONFIG, { ...baseValues, wizardKind: 'split', splitCol: null })).toBeNull();

    const xor = applyWizardRuleToConfig(BASE_CONFIG, { ...baseValues, wizardKind: 'xor' });
    expect(xor?.tables?.['pg::CORE.EVENTS'].exclusiveGroups?.[0].columns).toEqual(['CARD_NO', 'IBAN_NO']);
    expect(xor?.invariants?.[0].type).toBe('EXCLUSIVE_GROUP');
    expect(applyWizardRuleToConfig(BASE_CONFIG, { ...baseValues, wizardKind: 'xor', multiCols: ['ONLY1'] })).toBeNull();

    const uniq = applyWizardRuleToConfig(BASE_CONFIG, { ...baseValues, wizardKind: 'unique' });
    expect(uniq?.tables?.['pg::CORE.EVENTS'].logicalUniqueKeys?.[0].columns).toEqual(['CARD_NO', 'IBAN_NO']);
    expect(uniq?.invariants?.[0].type).toBe('LOGICAL_UNIQUE');

    const sm = applyWizardRuleToConfig(BASE_CONFIG, { ...baseValues, wizardKind: 'state-machine' });
    expect(sm?.tables?.['pg::CORE.EVENTS'].stateMachine?.states).toHaveLength(4);
    expect(sm?.invariants?.[0].type).toBe('STATE_MACHINE');

    const sfk = applyWizardRuleToConfig(BASE_CONFIG, { ...baseValues, wizardKind: 'scoped-fk' });
    expect(sfk?.tables?.['pg::CORE.EVENTS'].scopedForeignKeys?.[0].matchColumn).toBe('ORG_ID');
    expect(sfk?.invariants?.[0].type).toBe('SCOPED_FK');

    const nr = applyWizardRuleToConfig(BASE_CONFIG, { ...baseValues, wizardKind: 'intervals' });
    expect(nr?.tables?.['pg::CORE.EVENTS'].nonOverlappingRanges?.[0].contiguous).toBe(true);
    expect(nr?.invariants?.[0].type).toBe('NON_OVERLAPPING_RANGE');
    expect(
      applyWizardRuleToConfig(BASE_CONFIG, {
        ...baseValues,
        wizardKind: 'intervals',
        wizNrStartCol: 'START_DATE',
        wizNrEndCol: 'START_DATE',
      })
    ).toBeNull();
  });

  it('builds rule summaries across all 13 rule families, toggles invariants, and deletes with undo', () => {
    expect(
      resolveTableConfigKey(
        { ...BASE_CONFIG, tables: { 'CORE.EVENTS': { mode: 'GENERATE', columns: {} } } },
        'pg::CORE.EVENTS',
        'CORE.EVENTS',
        'EVENTS'
      )
    ).toBe('CORE.EVENTS');
    expect(
      resolveTableConfigKey(
        { ...BASE_CONFIG, tables: { EVENTS: { mode: 'GENERATE', columns: {} } } },
        'pg::CORE.EVENTS',
        'CORE.EVENTS',
        'EVENTS'
      )
    ).toBe('EVENTS');
    expect(resolveTableConfigKey(BASE_CONFIG, 'pg::CORE.EVENTS', 'CORE.EVENTS', 'EVENTS')).toBe('pg::CORE.EVENTS');

    const richTableConfig: TableConfig = {
      mode: 'GENERATE',
      columns: {},
      parentCardinalityRules: [
        { name: 'Ent seats', when: "#parent['TIER'] == 'ENT'", minPerParent: 2, maxPerParent: 4 },
      ],
      lifecycleChain: {
        sequenceColumn: 'SEQ_NO',
        dateColumn: 'START_DATE',
        steps: [
          {
            name: 'Created',
            minCount: 1,
            maxCount: 1,
            columnOverrides: { STATUS: { type: 'CONSTANT', constantValue: 'CREATED' } },
          },
          { name: 'Updated', minCount: 0, maxCount: 2 },
        ],
      },
      siblingSplits: [
        { name: 'Pct split', column: 'AMOUNT', mode: 'PARTITION', targetTotal: 100 },
        { name: 'Ledger', column: 'AMOUNT', mode: 'BALANCED_PAIRS' },
      ],
      exclusiveGroups: [{ name: 'Pay XOR', columns: ['CARD_NO', 'IBAN_NO'], required: false }],
      logicalUniqueKeys: [{ name: 'Uniq', columns: ['ACCOUNT_ID', 'STATUS'], where: "#row['STATUS'] == 'OPEN'" }],
      rowInvariants: [{ name: 'Pos amt', expression: "#row['AMOUNT'] > 0" }],
      stateMachine: {
        name: 'Claim Flow',
        stateColumn: 'STATUS',
        initialState: 'S1',
        states: [
          { name: 'S1', transitions: [] },
          { name: 'S2', transitions: [] },
          { name: 'S3', transitions: [] },
          { name: 'S4', transitions: [] },
          { name: 'S5', transitions: [] },
        ],
      },
      scopedForeignKeys: [
        { name: 'Org FK', fkColumns: ['BANK_ACCOUNT_ID'], matchColumn: 'ORG_ID', localColumn: 'ORG_ID' },
      ],
      nonOverlappingRanges: [
        {
          name: 'Rooms',
          startColumn: 'START_DATE',
          endColumn: 'END_DATE',
          contiguous: true,
          partitionColumns: ['ORG_ID'],
        },
      ],
      linkedColumns: [
        {
          name: 'Correlated',
          columns: ['AMOUNT', 'SEQ_NO'],
          correlations: [{ columnA: 'AMOUNT', columnB: 'SEQ_NO', r: 0.75 }],
        },
        { columns: ['AMOUNT'], correlations: [], withinParentConsistency: 0.6 },
        { columns: ['SEQ_NO'], correlations: [] },
      ],
      nullGroups: [
        { name: 'NullPair', columns: ['CARD_NO', 'IBAN_NO'], when: "#row['STATUS'] == 'OPEN'", nullRate: 1 },
        { columns: ['CARD_NO', 'IBAN_NO'], nullRate: 0.4 },
      ],
      timeSeriesDrifts: [
        { name: 'Walk', column: 'AMOUNT', autocorrelation: 1.0, partitionBy: 'ACCOUNT_ID' },
        { column: 'SEQ_NO', autocorrelation: 0.7 },
      ],
      categoricalDependencies: [
        {
          name: 'TierMap',
          givenColumns: ['STATUS'],
          targetColumn: 'CARD_NO',
          distributions: { OPEN: [{ value: 'VISA', weight: 1 }] },
        },
      ],
      selfRefHierarchy: { maxDepth: 4, rootRate: 0.2 },
    };

    const configWithRules: ProjectConfig = {
      ...BASE_CONFIG,
      tables: { 'pg::CORE.EVENTS': richTableConfig },
      invariants: [
        {
          name: 'Verify row',
          type: 'ROW_PREDICATE',
          table: 'pg::CORE.EVENTS',
          expression: "#row['AMOUNT'] > 0",
        },
      ],
    };

    const onConfigChange = vi.fn();
    const onDeleteWithUndo = vi.fn();
    const rows = buildRuleSummaries({
      tables: [PARENT_TABLE, CHILD_TABLE],
      config: configWithRules,
      onConfigChange,
      onDeleteWithUndo,
    });

    expect(rows.length).toBeGreaterThanOrEqual(17);
    const rowRule = rows.find((r) => r.sectionId === 'row-rules');
    expect(rowRule?.verified).toBe(true);
    // Toggle off an existing invariant
    rowRule?.onToggleVerify?.();
    expect(onConfigChange).toHaveBeenLastCalledWith(expect.objectContaining({ invariants: [] }));

    // Toggle on every unverified rule that supports toggle and exercise every onDelete callback
    for (const r of rows) {
      if (!r.verified && r.onToggleVerify) {
        r.onToggleVerify();
      }
      r.onDelete();
    }
    expect(onDeleteWithUndo).toHaveBeenCalledTimes(rows.length);
  });
});

describe('datePreview & columnRuleSummary helpers', () => {
  it('previews dynamic date expressions, SpEL references, ISO dates, and rejects invalid inputs', () => {
    expect(previewDynamicDate('')).toBeNull();
    expect(previewDynamicDate("#fk['ACCT']['OPENED_AT']")).toEqual({
      text: 'ACCT → OPENED_AT (per row)',
      valid: true,
    });
    expect(previewDynamicDate("#parent['CREATED_AT']")).toEqual({
      text: 'parent → CREATED_AT (per row)',
      valid: true,
    });
    expect(previewDynamicDate("#row['START_DATE']")).toEqual({ text: 'row → START_DATE (per row)', valid: true });
    expect(previewDynamicDate("#step['date'] + 1")).toEqual({ text: 'dynamic expression (per row)', valid: true });
    expect(previewDynamicDate('2026-02-28')).toEqual({ text: '2026-02-28', valid: true });
    expect(previewDynamicDate('2026-02-30')).toEqual({ text: 'Invalid calendar date', valid: false });
    expect(previewDynamicDate('not-a-date')?.valid).toBe(false);
    expect(previewDynamicDate('TODAY-1y+2m-1w+3d')?.valid).toBe(true);
    expect(previewDynamicDate('START_OF_MONTH')?.valid).toBe(true);
    expect(previewDynamicDate('END_OF_MONTH')?.valid).toBe(true);
    expect(previewDynamicDate('START_OF_YEAR')?.valid).toBe(true);
    expect(previewDynamicDate('END_OF_YEAR')?.valid).toBe(true);
    expect(previewDynamicDate('NOW-2h+15min')?.text).toMatch(/\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}/);
    expect(previewDynamicDate('TODAY+bad')?.valid).toBe(false);
    expect(previewDynamicDate('TODAY+5d junk')?.valid).toBe(false);

    // v0.8.0 unprefixed dynamic bounds & COALESCE(...)
    expect(previewDynamicDate('parent.opened_at')).toEqual({ text: 'parent → opened_at (per row)', valid: true });
    expect(previewDynamicDate('fk.account_id.opened_at')).toEqual({
      text: 'account_id → opened_at (per row)',
      valid: true,
    });
    expect(previewDynamicDate('fk.order_id.customer_id.created_at')).toEqual({
      text: 'order_id → customer_id.created_at (per row)',
      valid: true,
    });
    expect(previewDynamicDate('row.created_at')).toEqual({ text: 'row → created_at (per row)', valid: true });
    expect(previewDynamicDate('COALESCE(parent.deleted_at, TODAY)')?.valid).toBe(true);
    expect(previewDynamicDate('COALESCE(fk.acct_id.closed_at, parent.end_date, 2026-12-31)')?.valid).toBe(true);
    expect(previewDynamicDate('parent.')?.valid).toBe(false);
    expect(previewDynamicDate('fk.only_one')?.valid).toBe(false);
    expect(previewDynamicDate('COALESCE()')?.valid).toBe(false);
    expect(previewDynamicDate('COALESCE(parent.deleted_at, not-a-date)')?.valid).toBe(false);
    expect(previewDynamicDate('parent.opened_at', false)?.valid).toBe(false);
  });

  it('resolves table configs, patches, filters, keyboard navigation, and drivers', () => {
    const resolved = resolveTableConfig(BASE_CONFIG, CHILD_TABLE, 'pg::CORE.EVENTS');
    expect(resolved.mode).toBe('GENERATE');
    const patched = withTableConfigPatch(
      { ...BASE_CONFIG, tables: { 'CORE.EVENTS': resolved } },
      CHILD_TABLE,
      'pg::CORE.EVENTS',
      resolved,
      { rows: 250 }
    );
    expect(patched['pg::CORE.EVENTS'].rows).toBe(250);
    expect(patched['CORE.EVENTS']).toBeUndefined();

    expect(buildRowStrategyPatch('fixed', resolved, 500)).toMatchObject({ rows: 500, parentTable: undefined });
    expect(buildRowStrategyPatch('perParent', resolved, 500, 'pg::CORE.ACCOUNTS')).toMatchObject({
      parentTable: 'pg::CORE.ACCOUNTS',
      minPerParent: 1,
      maxPerParent: 3,
    });

    const summary = summarizeActiveBusinessRules({
      mode: 'GENERATE',
      columns: {},
      lifecycleChain: { steps: [{ name: 'A', minCount: 1, maxCount: 1 }] },
      stateMachine: { stateColumn: 'S', initialState: 'A', states: [{ name: 'A', transitions: [] }] },
      parentCardinalityRules: [{ minPerParent: 1, maxPerParent: 2 }],
      selfRefHierarchy: { maxDepth: 3 },
    });
    expect(summary.totalCount).toBe(4);
    expect(summary.badges).toContain('Tree Depth ≤ 3');

    const corrMap = buildCorrelatedColMap(
      [{ type: 'PERSON', columns: { first: 'STATUS' } }],
      [{ csvFile: 'ref.csv', columnMapping: { CARD_NO: 'card' } }]
    );
    expect(corrMap.get('STATUS')).toBe('PERSON');
    expect(corrMap.get('CARD_NO')).toBe('Lookup CSV (ref.csv)');

    const pkSet = new Set(['EVENT_ID']);
    const fkSet = new Set(['ACCOUNT_ID']);
    expect(
      filterTableColumns(CHILD_TABLE.columns, CHILD_TABLE.checkConstraints, {}, 'status', 'all', pkSet, fkSet, corrMap)
    ).toHaveLength(1);
    expect(
      filterTableColumns(CHILD_TABLE.columns, CHILD_TABLE.checkConstraints, {}, '', 'custom', pkSet, fkSet, corrMap)
    ).toHaveLength(2);
    expect(
      filterTableColumns(CHILD_TABLE.columns, CHILD_TABLE.checkConstraints, {}, '', 'keys', pkSet, fkSet, corrMap)
    ).toHaveLength(2);
    expect(
      filterTableColumns(
        CHILD_TABLE.columns,
        CHILD_TABLE.checkConstraints,
        {},
        '',
        'constrained',
        pkSet,
        fkSet,
        corrMap
      )
    ).toHaveLength(4);

    expect(getParentTableOptions(CHILD_TABLE, 'pg::CORE.EVENTS')).toEqual(['pg::CORE.ACCOUNTS']);
    expect(getChildTables([PARENT_TABLE, CHILD_TABLE], 'pg::CORE.ACCOUNTS')).toEqual([CHILD_TABLE]);

    const txt = document.createElement('input');
    txt.type = 'text';
    const chk = document.createElement('input');
    chk.type = 'checkbox';
    expect(isEditableInputTarget(txt)).toBe(true);
    expect(isEditableInputTarget(chk)).toBe(false);
    expect(isEditableInputTarget(document.createElement('textarea'))).toBe(true);
    expect(isEditableInputTarget(null)).toBe(false);

    const checkCfg = buildColumnCheckConfig(
      BASE_CONFIG,
      CHILD_TABLE,
      'pg::CORE.EVENTS',
      resolved,
      'Pos',
      "#row['AMOUNT'] > 0"
    );
    expect(checkCfg.invariants).toHaveLength(1);

    expect(getCardinalityDistributionPatch('UNIFORM', resolved)).toEqual({
      cardinalityDistribution: undefined,
      cardinalityMean: undefined,
      cardinalityDispersion: undefined,
    });
    expect(
      getCardinalityDistributionPatch('NEGATIVE_BINOMIAL', {
        ...resolved,
        cardinalityMean: 3,
        cardinalityDispersion: 1.5,
      })
    ).toEqual({
      cardinalityDistribution: 'NEGATIVE_BINOMIAL',
      cardinalityMean: 3,
      cardinalityDispersion: 1.5,
    });

    expect(
      getRowCountDriver({ ...resolved, lifecycleChain: { steps: [{ name: 'A', minCount: 1, maxCount: 1 }] } }, ['P'])
        ?.title
    ).toBe('Ordered Lifecycle Chain');
    expect(
      getRowCountDriver(
        {
          ...resolved,
          stateMachine: { stateColumn: 'S', initialState: 'A', states: [{ name: 'A', transitions: [] }] },
        },
        ['P']
      )?.title
    ).toBe('Branching State Machine');
    expect(
      getRowCountDriver({ ...resolved, parentCardinalityRules: [{ minPerParent: 1, maxPerParent: 2 }] }, ['P'])?.title
    ).toBe('Conditional Cardinality');
    expect(getRowCountDriver(resolved, ['P'])).toBeNull();

    expect(resolveColumnKeyboardAction('Escape', ['A', 'B'], 'A', 'A')).toEqual({ nextEditing: null });
    expect(resolveColumnKeyboardAction('j', ['A', 'B'], 'A', 'A')).toEqual({ nextFocused: 'B', nextEditing: 'B' });
    expect(resolveColumnKeyboardAction('ArrowUp', ['A', 'B'], null, 'A')).toEqual({ nextFocused: 'B' });
    expect(resolveColumnKeyboardAction('Enter', ['A', 'B'], null, 'B')).toEqual({ nextEditing: 'B' });
    expect(resolveColumnKeyboardAction('x', ['A', 'B'], null, 'B')).toBeNull();
  });

  it('summarizes every column generator rule type and constraint fallback', () => {
    const fkSet = new Set(['ACCOUNT_ID', 'BANK_ACCOUNT_ID']);
    const corrMap = new Map([['CARD_NO', 'PERSON']]);
    const dateCol = makeCol('START_DATE', 'DATE');
    const amtCol = makeCol('AMOUNT', 'DECIMAL');
    const txtCol = makeCol('STATUS', 'VARCHAR');

    expect(summarizeColumnRule(CHILD_TABLE.columns[11], {}, CHILD_TABLE, fkSet, corrMap).badge).toBe('DB Managed');
    expect(summarizeColumnRule(CHILD_TABLE.columns[1], {}, CHILD_TABLE, fkSet, corrMap).badge).toBe('Foreign Key');
    expect(summarizeColumnRule(CHILD_TABLE.columns[2], {}, CHILD_TABLE, fkSet, corrMap).badge).toBe('Mapped FK');
    expect(summarizeColumnRule(CHILD_TABLE.columns[9], {}, CHILD_TABLE, fkSet, corrMap).badge).toBe('PERSON');
    expect(summarizeColumnRule(txtCol, { template: 'luhn_card' }, CHILD_TABLE, fkSet, corrMap).badge).toBe('Template');
    expect(summarizeColumnRule(txtCol, { type: 'PATTERN', mask: 'ORD-####' }, CHILD_TABLE, fkSet, corrMap).detail).toBe(
      'ORD-####'
    );
    expect(
      summarizeColumnRule(txtCol, { type: 'SEQUENCE', format: '%06d', start: 10 }, CHILD_TABLE, fkSet, corrMap).detail
    ).toBe('%06d from 10');
    expect(summarizeColumnRule(txtCol, { type: 'REGEX', regex: '[A-Z]+' }, CHILD_TABLE, fkSet, corrMap).detail).toBe(
      '[A-Z]+'
    );
    expect(
      summarizeColumnRule(
        txtCol,
        { type: 'STRING', minLength: 3, maxLength: 8, charset: 'ALPHA' },
        CHILD_TABLE,
        fkSet,
        corrMap
      ).detail
    ).toBe('3–8 chars (ALPHA)');
    expect(
      summarizeColumnRule(
        txtCol,
        { type: 'CODE_SET', values: [{ value: 'A', weight: 2 }] },
        CHILD_TABLE,
        fkSet,
        corrMap
      ).detail
    ).toBe('A (2)');
    expect(
      summarizeColumnRule(
        dateCol,
        {
          type: 'RANGE',
          startDate: '2025-01-01',
          endDate: '2025-12-31',
          distribution: 'SEASONAL',
          businessDaysOnly: true,
        },
        CHILD_TABLE,
        fkSet,
        corrMap
      ).detail
    ).toContain('Mon–Fri');
    expect(
      summarizeColumnRule(
        amtCol,
        { type: 'RANGE', min: 10, max: 500, distribution: 'LOG_NORMAL' },
        CHILD_TABLE,
        fkSet,
        corrMap
      ).detail
    ).toBe('10 .. 500 · LOG_NORMAL');
    expect(
      summarizeColumnRule(
        dateCol,
        { type: 'RELATIVE_DATE', afterColumn: 'CREATED_AT', minDays: 1, maxDays: 5, businessDaysOnly: true },
        CHILD_TABLE,
        fkSet,
        corrMap
      ).detail
    ).toContain('after CREATED_AT');
    expect(
      summarizeColumnRule(
        amtCol,
        { type: 'LEGACY_DATE', format: 'yyyyMMdd', businessDaysOnly: true },
        CHILD_TABLE,
        fkSet,
        corrMap
      ).detail
    ).toBe('yyyyMMdd · Mon–Fri');
    expect(
      summarizeColumnRule(txtCol, { type: 'FAKER', provider: 'name.firstName' }, CHILD_TABLE, fkSet, corrMap).detail
    ).toBe('name.firstName');
    expect(
      summarizeColumnRule(amtCol, { type: 'COMPUTED', expression: '#row["A"] * 2' }, CHILD_TABLE, fkSet, corrMap).badge
    ).toBe('Formula');
    expect(
      summarizeColumnRule(
        txtCol,
        { type: 'CONDITIONAL', cases: [{ when: "#row['X'] == 1" }, { when: "#row['X'] == 2" }] },
        CHILD_TABLE,
        fkSet,
        corrMap
      ).badge
    ).toBe('If / Else (2)');
    expect(
      summarizeColumnRule(txtCol, { type: 'CONDITIONAL', when: "#row['X'] == 1" }, CHILD_TABLE, fkSet, corrMap).badge
    ).toBe('If / Else');
    expect(summarizeColumnRule(txtCol, { type: 'CONDITIONAL' }, CHILD_TABLE, fkSet, corrMap).detail).toBe(
      'Conditional rule'
    );
    expect(
      summarizeColumnRule(
        amtCol,
        {
          type: 'WEIGHTED_MIX',
          variants: [
            { label: 'Normal', weight: 80, rule: { type: 'RANGE' } },
            { weight: 20, rule: { type: 'CONSTANT' } },
          ],
        },
        CHILD_TABLE,
        fkSet,
        corrMap
      ).detail
    ).toContain('80% Normal');
    expect(
      summarizeColumnRule(amtCol, { type: 'WEIGHTED_MIX', variants: [] }, CHILD_TABLE, fkSet, corrMap).detail
    ).toBe('No variants configured');
    expect(
      summarizeColumnRule(
        txtCol,
        { type: 'PAYLOAD', payloadFormat: 'XML', payloadTemplate: '<a/>' },
        CHILD_TABLE,
        fkSet,
        corrMap
      ).badge
    ).toBe('XML');
    expect(
      summarizeColumnRule(txtCol, { type: 'CONSTANT', constantValue: 'USD' }, CHILD_TABLE, fkSet, corrMap).detail
    ).toBe('USD');
    // CHECK fallbacks
    expect(summarizeColumnRule(txtCol, {}, CHILD_TABLE, fkSet, new Map()).badge).toBe('Auto ENUM');
    expect(summarizeColumnRule(CHILD_TABLE.columns[9], {}, CHILD_TABLE, fkSet, new Map()).badge).toBe('Auto CHECK');
    expect(summarizeColumnRule(CHILD_TABLE.columns[8], {}, CHILD_TABLE, fkSet, new Map()).detail).toBe('>= START_DATE');
    expect(summarizeColumnRule(amtCol, {}, CHILD_TABLE, fkSet, new Map()).detail).toBe('[0..9999]');
    expect(summarizeColumnRule(makeCol('FREE_TEXT', 'VARCHAR'), {}, CHILD_TABLE, fkSet, new Map()).badge).toBe('Auto');
  });
});

describe('sourceHelpers & vendingHelpers', () => {
  it('formats data source colors, JDBC URLs, rule badges, row summaries, and cross-DS suggestions', () => {
    expect(dataSourceColor(0)).toBe('indigo');
    expect(dataSourceColor(6)).toBe('indigo');
    expect(summarizeJdbcUrl(undefined)).toBeNull();
    expect(summarizeJdbcUrl('jdbc:postgresql://localhost:5432/mydb?ssl=true')).toBe('postgresql://localhost:5432/mydb');
    expect(summarizeJdbcUrl('jdbc:postgresql://' + 'a'.repeat(70))).toMatch(/\.\.\.$/);

    const cfg: ProjectConfig = {
      ...BASE_CONFIG,
      tables: {
        'pg::CORE.EVENTS': {
          mode: 'GENERATE',
          columns: {},
          lifecycleChain: { steps: [{ name: 'A', minCount: 1, maxCount: 1 }] },
          stateMachine: { stateColumn: 'S', initialState: 'A', states: [{ name: 'A', transitions: [] }] },
          parentCardinalityRules: [{ minPerParent: 1, maxPerParent: 2 }],
          siblingSplits: [{ column: 'AMOUNT' }],
          scopedForeignKeys: [{ fkColumns: ['BANK_ACCOUNT_ID'], matchColumn: 'ORG_ID', localColumn: 'ORG_ID' }],
          nonOverlappingRanges: [{ startColumn: 'START_DATE', endColumn: 'END_DATE' }],
          exclusiveGroups: [{ columns: ['CARD_NO', 'IBAN_NO'] }],
          logicalUniqueKeys: [{ columns: ['STATUS'] }],
          rowInvariants: [{ expression: 'true' }],
          linkedColumns: [{ columns: ['AMOUNT', 'SEQ_NO'], correlations: [] }],
          nullGroups: [{ columns: ['CARD_NO', 'IBAN_NO'] }],
          timeSeriesDrifts: [{ column: 'AMOUNT' }],
          categoricalDependencies: [{ givenColumns: ['STATUS'], targetColumn: 'CARD_NO', distributions: {} }],
          selfRefHierarchy: { maxDepth: 4 },
        },
      },
    };
    expect(getTableRuleBadges(CHILD_TABLE, cfg)).toHaveLength(14);
    expect(getTableRuleBadges(PARENT_TABLE, cfg)).toEqual([]);

    expect(
      getTableRowSummary(PARENT_TABLE, {
        ...BASE_CONFIG,
        tables: { 'pg::CORE.ACCOUNTS': { mode: 'SKIP', columns: {} } },
      }).text
    ).toBe('Skipped');
    expect(
      getTableRowSummary(PARENT_TABLE, {
        ...BASE_CONFIG,
        tables: { 'pg::CORE.ACCOUNTS': { mode: 'SEED_FILE', seedFile: 'a.csv', columns: {} } },
      }).text
    ).toBe('CSV (a.csv)');
    expect(
      getTableRowSummary(PARENT_TABLE, {
        ...BASE_CONFIG,
        tables: { 'pg::CORE.ACCOUNTS': { mode: 'EXISTING_DB', columns: {} } },
      }).text
    ).toBe('Live DB lookup');
    expect(getTableRowSummary(CHILD_TABLE, cfg).text).toBe('Auto (lifecycle)');
    expect(
      getTableRowSummary(PARENT_TABLE, {
        ...BASE_CONFIG,
        tables: { 'pg::CORE.ACCOUNTS': { mode: 'GENERATE', minPerParent: 2, maxPerParent: 5, columns: {} } },
      }).text
    ).toBe('2–5× / parent');
    expect(getTableRowSummary(PARENT_TABLE, BASE_CONFIG).text).toBe('100 rows');

    const otherDsTable: TableDef = {
      id: { dataSource: 'oracle', schema: 'FIN', name: 'LEDGER' },
      columns: [makeCol('LEDGER_ID', 'BIGINT'), makeCol('ACCOUNT_ID', 'BIGINT')],
      primaryKeyColumns: ['LEDGER_ID'],
      foreignKeys: [],
      checkConstraints: [],
    };
    expect(computeSuggestedCrossMappings([PARENT_TABLE, otherDsTable], 1, [])).toEqual([]);
    const suggested = computeSuggestedCrossMappings([PARENT_TABLE, otherDsTable], 2, []);
    expect(suggested).toHaveLength(1);
    expect(suggested[0].name).toBe('MAP_LEDGER_TO_ACCOUNTS');
    // Already mapped pair is excluded
    expect(
      computeSuggestedCrossMappings([PARENT_TABLE, otherDsTable], 2, [
        {
          name: 'M1',
          sourceTable: 'oracle::FIN.LEDGER',
          sourceColumns: ['ACCOUNT_ID'],
          targetTable: 'pg::CORE.ACCOUNTS',
          targetColumns: ['ACCOUNT_ID'],
        },
      ])
    ).toEqual([]);
  });

  it('handles vendingHelpers colors, row summaries, output formatting, and code snippets', () => {
    expect(EMPTY_VEND_SCENARIO_FORM.outputFormat).toBe('JSON');
    expect(leaseStatusColor('AVAILABLE')).toBe('teal');
    expect(leaseStatusColor('CHECKED_OUT')).toBe('indigo');
    expect(leaseStatusColor('EXPIRED_PENDING_ROLLBACK')).toBe('orange');
    expect(leaseStatusColor('RELEASED')).toBe('gray');

    expect(summarizeRowCounts({})).toBe('0 rows');
    expect(summarizeRowCounts({ ORDERS: 3, ITEMS: 7 })).toBe('10 rows (2 tbl)');

    expect(formatOutputPreview('SQL', {}, 'INSERT INTO t VALUES (1);')).toBe('INSERT INTO t VALUES (1);');
    expect(formatOutputPreview('CSV', {}, null, { 't.csv': 'id\n1' })).toBe('--- t.csv ---\nid\n1');
    expect(formatOutputPreview('JSON', { t: [{ id: 1 }] })).toContain('"id": 1');

    const snippets = buildVendingSnippets('http://localhost:8080', 'shop', 'vip-order');
    expect(snippets.curl).toContain('/scenarios/vip-order/checkout');
    expect(snippets.playwright).toContain('pw-worker-');
    expect(snippets.junit).toContain('/projects/shop/vend');
  });

  it('covers schemaTypes formatting and project scope resolution', () => {
    expect(formatSqlTableName({ dataSource: 'pg', schema: null, name: 'USERS' })).toBe('USERS');
    expect(formatTableId({ dataSource: null, schema: 'CORE', name: 'USERS' })).toBe('CORE.USERS');

    const unscoped = resolveProjectScope([PARENT_TABLE, CHILD_TABLE], []);
    expect(unscoped.hasScope).toBe(false);
    expect(unscoped.coreIds.size).toBe(2);

    const scoped = resolveProjectScope([PARENT_TABLE, CHILD_TABLE], ['EVENTS']);
    expect(scoped.hasScope).toBe(true);
    expect(scoped.coreIds.has('pg::CORE.EVENTS')).toBe(true);
    expect(scoped.fkDepIds.has('pg::CORE.ACCOUNTS')).toBe(true);
    expect(scoped.corePlusFkIds.size).toBe(2);

    expect(formatBytes(512)).toBe('512 B');
    expect(formatBytes(2048)).toBe('2.0 KB');
    expect(formatBytes(2 * 1024 * 1024)).toBe('2.00 MB');

    expect(formatDurationSeconds(1500)).toBe('1.50 s');
    expect(formatDurationSeconds(125_000)).toBe('2m 5.00 s');
    expect(formatDurationBoth(2500)).toContain('2.50 s');

    expect(formatDialectLabel('DB2_ZOS')).toBe('DB2 z/OS');
    expect(formatDialectLabel('DB2_LUW')).toBe('DB2 LUW');
    expect(formatDialectLabel('SQL_SERVER')).toBe('SQL Server');
    expect(formatDialectLabel('POSTGRESQL')).toBe('PostgreSQL');
    expect(formatDialectLabel('MYSQL')).toBe('MySQL');
    expect(formatDialectLabel('ORACLE')).toBe('Oracle');
    expect(formatDialectLabel('GENERIC')).toBe('Generic SQL');
  });
});
