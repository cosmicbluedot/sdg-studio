import {
  type ColumnDef,
  formatSqlTableName,
  formatTableId,
  type GeneratorType,
  type ProjectConfig,
  type TableConfig,
  type TableDef,
  type TableMode,
} from '../../types';

export const GENERATOR_OPTIONS: { value: GeneratorType; label: string }[] = [
  { value: 'AUTO', label: 'Auto (Smart Default)' },
  { value: 'PATTERN', label: 'Mask / Pattern (e.g. CUST-#####)' },
  { value: 'SEQUENCE', label: 'Formatted Sequence (%09d)' },
  { value: 'REGEX', label: 'Regular Expression' },
  { value: 'STRING', label: 'Random String (Length + Charset)' },
  { value: 'CODE_SET', label: 'Allowed Codes / Enum (Weighted)' },
  { value: 'RANGE', label: 'Number or Date Range' },
  { value: 'RELATIVE_DATE', label: 'Date Relative to Another Column' },
  { value: 'LEGACY_DATE', label: 'Legacy Date (YYYYMMDD Number/Text)' },
  { value: 'PAYLOAD', label: 'JSON / XML Payload Template' },
  { value: 'FAKER', label: 'Realistic Faker Preset' },
  { value: 'CONDITIONAL', label: 'Conditional (If / Else If / Else)' },
  { value: 'WEIGHTED_MIX', label: 'Weighted Mix (e.g. 80% Normal / 20% Outliers)' },
  { value: 'COMPUTED', label: 'Formula (SpEL Expression)' },
  { value: 'CONSTANT', label: 'Fixed Value' },
];

export const POPULATE_OPTIONS: { value: TableMode; label: string }[] = [
  { value: 'GENERATE', label: 'Generate synthetic rows' },
  { value: 'SKIP', label: 'Skip table (e.g., trigger-populated audit)' },
  { value: 'EXISTING_DB', label: 'Use existing rows from live DB (lookup)' },
  { value: 'SEED_FILE', label: 'Load static rows from CSV file' },
];

export const START_DATE_PRESETS = [
  { label: 'Today', value: 'TODAY' },
  { label: 'Yesterday (-1d)', value: 'TODAY-1d' },
  { label: '-30d', value: 'TODAY-30d' },
  { label: '-5m', value: 'TODAY-5m' },
  { label: '-1y', value: 'TODAY-1y' },
  { label: 'Start of Year', value: 'START_OF_YEAR' },
];

export const END_DATE_PRESETS = [
  { label: 'Today', value: 'TODAY' },
  { label: 'Yesterday (-1d)', value: 'TODAY-1d' },
  { label: '+30d', value: 'TODAY+30d' },
  { label: '+90d', value: 'TODAY+90d' },
  { label: '+1y', value: 'TODAY+1y' },
  { label: 'End of Year', value: 'END_OF_YEAR' },
];

export { buildFakerSelectData, FAKER_PRESET_GROUPS as FAKER_PRESETS } from './fakerPresets';

export const PATTERN_PRESETS = ['CUST-#####', 'ORD-######', 'ACC-####-????', '###-###-####', '#########'];
export const CHARSET_OPTIONS = ['ALPHANUMERIC', 'ALPHANUMERIC_UPPER', 'NUMERIC', 'ALPHA', 'UPPERCASE', 'LOWERCASE'];
export const CONSTANT_DATE_PRESETS = ['TODAY', 'TODAY-1d', 'TODAY-30d', 'TODAY-5m', 'TODAY-1y', 'TODAY+30d', 'NOW'];

export const LAG_CURVE_OPTIONS = [
  { value: 'UNIFORM', label: 'Flat (Uniform)' },
  { value: 'EXPONENTIAL', label: 'Quick then tapering (Exponential)' },
  { value: 'LOG_NORMAL', label: 'Typical lag + long tail (Log-Normal)' },
  { value: 'NORMAL', label: 'Bell curve around typical lag (Normal)' },
];

export const BRANCH_SUBRULE_OPTIONS = [
  { value: 'NULL', label: 'Leave NULL' },
  { value: 'CONSTANT', label: 'Fixed / Dynamic Value' },
  { value: 'RANGE', label: 'Number / Date Range' },
  { value: 'PATTERN', label: 'Pattern Mask' },
  { value: 'RELATIVE_DATE', label: 'Relative Date' },
  { value: 'AUTO', label: 'Auto (Smart Default)' },
];

export const MIX_SUBRULE_OPTIONS = [
  { value: 'RANGE', label: 'Number / Date Range' },
  { value: 'CONSTANT', label: 'Fixed / Dynamic Value' },
  { value: 'PATTERN', label: 'Pattern Mask' },
  { value: 'FAKER', label: 'Faker Preset' },
  { value: 'RELATIVE_DATE', label: 'Relative Date' },
  { value: 'AUTO', label: 'Auto (Smart Default)' },
];

export const CARDINALITY_DISTRIBUTION_OPTIONS = [
  { value: 'UNIFORM', label: 'Flat count' },
  { value: 'POISSON', label: 'Poisson count' },
  { value: 'NEGATIVE_BINOMIAL', label: 'Spiky (Neg. Bin.)' },
];

export const ROW_STRATEGY_OPTIONS = [
  { value: 'fixed', label: 'Fixed row count' },
  { value: 'perParent', label: 'Per parent record' },
];

export const FK_DISTRIBUTION_OPTIONS = [
  { value: 'UNIFORM', label: 'Uniform' },
  { value: 'ZIPF', label: '80/20 Skew (Zipf)' },
];

export type ColFilter = 'all' | 'custom' | 'keys' | 'constrained';

export function previewDynamicDate(raw?: string, allowSpel = true): { text: string; valid: boolean } | null {
  if (!raw || !raw.trim()) return null;
  const s = raw.trim();
  if (allowSpel && /#(?:fk|parent|row|step)\b/.test(s)) {
    const fkMatch = /^#fk\s*\[\s*['"]([^'"]+)['"]\s*\]\s*\[\s*['"]([^'"]+)['"]\s*\]$/.exec(s);
    if (fkMatch) return { text: `${fkMatch[1]} → ${fkMatch[2]} (per row)`, valid: true };
    const parentMatch = /^#parent\s*\[\s*['"]([^'"]+)['"]\s*\]$/.exec(s);
    if (parentMatch) return { text: `parent → ${parentMatch[1]} (per row)`, valid: true };
    const rowMatch = /^#row\s*\[\s*['"]([^'"]+)['"]\s*\]$/.exec(s);
    if (rowMatch) return { text: `row → ${rowMatch[1]} (per row)`, valid: true };
    return { text: 'dynamic expression (per row)', valid: true };
  }
  const isoMatch = /^(\d{4})-(\d{2})-(\d{2})(?:[T ](\d{2}:\d{2}:\d{2}))?$/.exec(s);
  if (isoMatch) {
    const dt = new Date(Number(isoMatch[1]), Number(isoMatch[2]) - 1, Number(isoMatch[3]));
    if (
      dt.getFullYear() === Number(isoMatch[1]) &&
      dt.getMonth() === Number(isoMatch[2]) - 1 &&
      dt.getDate() === Number(isoMatch[3])
    ) {
      return { text: s, valid: true };
    }
    return { text: 'Invalid calendar date', valid: false };
  }

  const anchorMatch =
    /^(TODAY|CURRENT_DATE|NOW|CURRENT_TIMESTAMP|START_OF_MONTH|END_OF_MONTH|START_OF_YEAR|END_OF_YEAR)(.*)$/i.exec(s);
  if (!anchorMatch) {
    return { text: 'Use YYYY-MM-DD or TODAY-1d / TODAY-5m', valid: false };
  }
  const anchor = anchorMatch[1].toUpperCase();
  const rem = anchorMatch[2].trim();
  const now = new Date();
  let cur = new Date(
    now.getFullYear(),
    now.getMonth(),
    now.getDate(),
    now.getHours(),
    now.getMinutes(),
    now.getSeconds()
  );
  if (anchor === 'START_OF_MONTH') cur.setDate(1);
  else if (anchor === 'END_OF_MONTH') cur = new Date(now.getFullYear(), now.getMonth() + 1, 0);
  else if (anchor === 'START_OF_YEAR') cur = new Date(now.getFullYear(), 0, 1);
  else if (anchor === 'END_OF_YEAR') cur = new Date(now.getFullYear(), 11, 31);

  if (rem) {
    const termRe =
      /\s*([+-])\s*(\d+)\s*(years?|yrs?|y|months?|mons?|mo|minutes?|mins?|min|m|weeks?|wks?|w|days?|d|hours?|hrs?|h)?\s*/gi;
    let pos = 0;
    let m = termRe.exec(rem);
    while (m !== null) {
      if (m.index !== pos) return { text: 'Invalid offset syntax', valid: false };
      const sign = m[1] === '-' ? -1 : 1;
      const amt = Number(m[2]) * sign;
      const unit = (m[3] || 'd').toLowerCase();
      if (unit.startsWith('y')) cur.setFullYear(cur.getFullYear() + amt);
      else if (unit === 'm' || unit.startsWith('mo')) cur.setMonth(cur.getMonth() + amt);
      else if (unit.startsWith('w')) cur.setDate(cur.getDate() + amt * 7);
      else if (unit.startsWith('d')) cur.setDate(cur.getDate() + amt);
      else if (unit.startsWith('h')) cur.setHours(cur.getHours() + amt);
      else if (unit.startsWith('min')) cur.setMinutes(cur.getMinutes() + amt);
      else return { text: `Unknown unit '${unit}'`, valid: false };
      pos = termRe.lastIndex;
      m = termRe.exec(rem);
    }
    if (pos !== rem.length) return { text: 'Invalid offset syntax', valid: false };
  }

  const pad = (n: number) => String(n).padStart(2, '0');
  const datePart = `${cur.getFullYear()}-${pad(cur.getMonth() + 1)}-${pad(cur.getDate())}`;
  const showTime =
    anchor === 'NOW' ||
    anchor === 'CURRENT_TIMESTAMP' ||
    /\d+\s*(h|hr|hrs|hour|hours|min|mins|minute|minutes)\b/i.test(rem);
  return {
    text: showTime ? `${datePart} ${pad(cur.getHours())}:${pad(cur.getMinutes())}:${pad(cur.getSeconds())}` : datePart,
    valid: true,
  };
}

export function resolveTableConfig(config: ProjectConfig, table: TableDef, tableKey: string): TableConfig {
  const existing = config.tables?.[tableKey] ??
    config.tables?.[formatSqlTableName(table.id)] ??
    config.tables?.[table.id.name] ?? { mode: 'GENERATE', columns: {} };
  return {
    ...existing,
    mode: existing.mode ?? 'GENERATE',
    fkDistribution: existing.fkDistribution ?? 'UNIFORM',
    correlatedGroups: existing.correlatedGroups ?? [],
    scenarios: existing.scenarios ?? [],
    rollups: existing.rollups ?? [],
    lookupGroups: existing.lookupGroups ?? [],
    parentCardinalityRules: existing.parentCardinalityRules ?? [],
    siblingSplits: existing.siblingSplits ?? [],
    exclusiveGroups: existing.exclusiveGroups ?? [],
    logicalUniqueKeys: existing.logicalUniqueKeys ?? [],
    rowInvariants: existing.rowInvariants ?? [],
    columns: existing.columns ?? {},
  };
}

export function withTableConfigPatch(
  config: ProjectConfig,
  table: TableDef,
  tableKey: string,
  tableCfg: TableConfig,
  patch: Partial<TableConfig>
): Record<string, TableConfig> {
  const nextTables = { ...config.tables };
  delete nextTables[formatSqlTableName(table.id)];
  delete nextTables[table.id.name];
  nextTables[tableKey] = { ...tableCfg, ...patch };
  return nextTables;
}

export function buildRowStrategyPatch(
  strategy: 'fixed' | 'perParent',
  tableCfg: TableConfig,
  defaultRows: number,
  defaultParent?: string
): Partial<TableConfig> {
  if (strategy === 'fixed') {
    return {
      rows: tableCfg.rows ?? defaultRows ?? 100,
      parentTable: undefined,
      minPerParent: undefined,
      maxPerParent: undefined,
    };
  }
  return {
    rows: undefined,
    parentTable: tableCfg.parentTable ?? defaultParent,
    minPerParent: tableCfg.minPerParent ?? 1,
    maxPerParent: tableCfg.maxPerParent ?? 3,
  };
}

export function summarizeActiveBusinessRules(tableCfg: TableConfig): { badges: string[]; totalCount: number } {
  const badges: string[] = [];
  let totalCount = 0;

  const lifecycleSteps = tableCfg.lifecycleChain?.steps?.length ?? 0;
  if (lifecycleSteps > 0) {
    badges.push(`Step History (${lifecycleSteps})`);
    totalCount += 1;
  }
  const stateCount = tableCfg.stateMachine?.states?.length ?? 0;
  if (stateCount > 0) {
    badges.push(`Branching Flow (${stateCount})`);
    totalCount += 1;
  }
  const listChecks: [string, number][] = [
    ['Child Count', tableCfg.parentCardinalityRules?.length ?? 0],
    ['Exact Total', tableCfg.siblingSplits?.length ?? 0],
    ['Same Owner', tableCfg.scopedForeignKeys?.length ?? 0],
    ['No Overlap', tableCfg.nonOverlappingRanges?.length ?? 0],
    ['Linked Stats', tableCfg.linkedColumns?.length ?? 0],
    ['Blank Together', tableCfg.nullGroups?.length ?? 0],
    ['Time Drift', tableCfg.timeSeriesDrifts?.length ?? 0],
    ['Category Link', tableCfg.categoricalDependencies?.length ?? 0],
    ['Either / Or', tableCfg.exclusiveGroups?.length ?? 0],
    ['No Duplicates', tableCfg.logicalUniqueKeys?.length ?? 0],
    ['Row Check', tableCfg.rowInvariants?.length ?? 0],
  ];
  for (const [label, count] of listChecks) {
    if (count > 0) {
      badges.push(`${label} (${count})`);
      totalCount += count;
    }
  }
  if (tableCfg.selfRefHierarchy != null) {
    badges.push(`Tree Depth ≤ ${tableCfg.selfRefHierarchy.maxDepth ?? 5}`);
    totalCount += 1;
  }
  return { badges, totalCount };
}

export function buildCorrelatedColMap(
  correlatedGroups: TableConfig['correlatedGroups'],
  lookupGroups: TableConfig['lookupGroups']
): Map<string, string> {
  const m = new Map<string, string>();
  for (const g of correlatedGroups ?? []) {
    for (const c of Object.values(g.columns ?? {})) m.set(c.toUpperCase(), g.type);
  }
  for (const lg of lookupGroups ?? []) {
    for (const c of Object.keys(lg.columnMapping ?? {})) m.set(c.toUpperCase(), `Lookup CSV (${lg.csvFile})`);
  }
  return m;
}

export function filterTableColumns(
  columns: TableDef['columns'],
  checkConstraints: TableDef['checkConstraints'],
  columnRules: TableConfig['columns'],
  colSearch: string,
  colFilter: ColFilter,
  pkColSet: Set<string>,
  fkColSet: Set<string>,
  correlatedByCol: Map<string, string>
): ColumnDef[] {
  const q = colSearch.trim().toLowerCase();
  return columns.filter((col) => {
    if (q && !col.name.toLowerCase().includes(q) && !col.rawSqlType.toLowerCase().includes(q)) return false;
    const rule = columnRules?.[col.name];
    const hasCustom = Boolean(
      rule && ((rule.type && rule.type !== 'AUTO') || rule.template || (rule.nullRate ?? 0) > 0)
    );
    const isKey = pkColSet.has(col.name.toUpperCase()) || fkColSet.has(col.name.toUpperCase());
    const hasCheck = checkConstraints.some((c) => c.columnName?.toUpperCase() === col.name.toUpperCase());
    if (colFilter === 'custom') return hasCustom || correlatedByCol.has(col.name.toUpperCase());
    if (colFilter === 'keys') return isKey;
    if (colFilter === 'constrained') return hasCheck;
    return true;
  });
}

export function getParentTableOptions(table: TableDef, tableKey: string): string[] {
  return Array.from(
    new Set(
      table.foreignKeys
        .filter((fk) => formatTableId(fk.targetTable) !== tableKey)
        .map((fk) => formatTableId(fk.targetTable))
    )
  );
}

export function getChildTables(allTables: TableDef[], tableKey: string): TableDef[] {
  return allTables.filter((t) =>
    t.foreignKeys.some((fk) => formatTableId(fk.targetTable) === tableKey && formatTableId(t.id) !== tableKey)
  );
}

export function isEditableInputTarget(target: HTMLElement | null): boolean {
  const tag = target?.tagName;
  const inputType = tag === 'INPUT' ? (target as HTMLInputElement).type : '';
  return Boolean(
    (tag === 'INPUT' && !['radio', 'checkbox', 'button'].includes(inputType)) ||
      tag === 'TEXTAREA' ||
      tag === 'SELECT' ||
      target?.isContentEditable ||
      target?.closest('.cm-content')
  );
}

export function buildColumnCheckConfig(
  config: ProjectConfig,
  table: TableDef,
  tableKey: string,
  tableCfg: TableConfig,
  name: string,
  expression: string
): ProjectConfig {
  return {
    ...config,
    tables: withTableConfigPatch(config, table, tableKey, tableCfg, {
      rowInvariants: [...(tableCfg.rowInvariants ?? []), { name, expression }],
    }),
    invariants: [
      ...(config.invariants ?? []),
      { name: `Verify: ${name}`, type: 'ROW_PREDICATE', table: tableKey, expression },
    ],
  };
}

export function removeColumnCheckConfig(
  config: ProjectConfig,
  table: TableDef,
  tableKey: string,
  tableCfg: TableConfig,
  idx: number
): ProjectConfig {
  const removed = (tableCfg.rowInvariants ?? [])[idx];
  const nextRowInvariants = (tableCfg.rowInvariants ?? []).filter((_, i) => i !== idx);
  const nextInvariants = removed
    ? (config.invariants ?? []).filter(
        (inv) =>
          !(
            inv.type === 'ROW_PREDICATE' &&
            inv.table.toLowerCase() === tableKey.toLowerCase() &&
            inv.expression === removed.expression &&
            inv.name === `Verify: ${removed.name}`
          )
      )
    : config.invariants;
  return {
    ...config,
    tables: withTableConfigPatch(config, table, tableKey, tableCfg, { rowInvariants: nextRowInvariants }),
    invariants: nextInvariants,
  };
}

export function getCardinalityDistributionPatch(value: string | null, tableCfg: TableConfig): Partial<TableConfig> {
  return {
    cardinalityDistribution:
      !value || value === 'UNIFORM' ? undefined : (value as TableConfig['cardinalityDistribution']),
    cardinalityMean: !value || value === 'UNIFORM' ? undefined : tableCfg.cardinalityMean,
    cardinalityDispersion: value === 'NEGATIVE_BINOMIAL' ? tableCfg.cardinalityDispersion : undefined,
  };
}

export interface RowCountDriverInfo {
  color: string;
  title: string;
  prefix: string;
  code1?: string;
  mid?: string;
  parent: string | undefined;
}

export function getRowCountDriver(tableCfg: TableConfig, parentOptions: string[]): RowCountDriverInfo | null {
  if ((tableCfg.lifecycleChain?.steps?.length ?? 0) > 0) {
    return {
      color: 'teal',
      title: 'Ordered Lifecycle Chain',
      prefix: `${tableCfg.lifecycleChain!.steps.length} steps per parent in `,
      parent: tableCfg.lifecycleChain!.parentTable || tableCfg.parentTable || parentOptions[0],
    };
  }
  if ((tableCfg.stateMachine?.states?.length ?? 0) > 0) {
    return {
      color: 'gray',
      title: 'Branching State Machine',
      prefix: `${tableCfg.stateMachine!.states.length} states starting at `,
      code1: tableCfg.stateMachine!.initialState,
      mid: ' per parent in ',
      parent: tableCfg.stateMachine!.parentTable || tableCfg.parentTable || parentOptions[0],
    };
  }
  if ((tableCfg.parentCardinalityRules?.length ?? 0) > 0) {
    return {
      color: 'indigo',
      title: 'Conditional Cardinality',
      prefix: `${tableCfg.parentCardinalityRules!.length} rules on `,
      parent: tableCfg.parentTable || parentOptions[0],
    };
  }
  return null;
}

export function resolveColumnKeyboardAction(
  key: string,
  editableColNames: string[],
  editingColName: string | null,
  focusedColName: string | null
): { nextFocused?: string; nextEditing?: string | null } | null {
  if (key === 'Escape' && editingColName) return { nextEditing: null };
  if (key === 'j' || key === 'ArrowDown' || key === 'k' || key === 'ArrowUp') {
    const curName = editingColName ?? focusedColName;
    const curIdx = curName ? editableColNames.indexOf(curName) : -1;
    const delta = key === 'j' || key === 'ArrowDown' ? 1 : -1;
    const nextName =
      editableColNames[curIdx < 0 ? 0 : (curIdx + delta + editableColNames.length) % editableColNames.length];
    return editingColName ? { nextFocused: nextName, nextEditing: nextName } : { nextFocused: nextName };
  }
  if (key === 'Enter' && !editingColName && focusedColName) return { nextEditing: focusedColName };
  return null;
}
