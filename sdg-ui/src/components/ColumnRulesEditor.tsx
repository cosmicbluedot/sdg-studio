import { useEffect, useMemo, useRef, useState } from 'react';
import {
  ActionIcon,
  Alert,
  Badge,
  Button,
  Card,
  Divider,
  Drawer,
  FileButton,
  Group,
  Kbd,
  Loader,
  NumberInput,
  ScrollArea,
  SegmentedControl,
  Select,
  SimpleGrid,
  Slider,
  Stack,
  Switch,
  Table,
  Tabs,
  Text,
  TextInput,
  Tooltip,
} from '@mantine/core';
import { useElementSize, useMediaQuery } from '@mantine/hooks';
import { notifications } from '@mantine/notifications';
import {
  Calculator,
  Eye,
  FileSpreadsheet,
  FlaskConical,
  History,
  KeyRound,
  Link2,
  Lock,
  Plus,
  RefreshCw,
  RotateCcw,
  Save,
  Search,
  ShieldCheck,
  SlidersHorizontal,
  Sparkles,
  Table2,
  Trash2,
  Upload,
  Users,
  X,
} from 'lucide-react';
import { api } from '../api';
import { formatSqlType } from '../utils/sqlTypeFormat';
import { EmptyState } from './ui/EmptyState';
import { BusinessRulesPanel, type BusinessRuleSectionId } from './BusinessRulesPanel';
import { summarizeColumnRule } from './tables/columnRuleSummary';
import { SamplePreviewCard } from './tables/SamplePreviewCard';
import { RuleExamplePopover } from './RuleExamplePopover';
import { NumericCurveEditor, SeasonalDateEditor } from './StatisticalRangeEditor';
import { ValidationIssuesBanner } from './ValidationIssuesBanner';
import { formatSpelToPlainEnglish, VisualConditionBuilder } from './VisualConditionBuilder';
import {
  formatSqlTableName,
  formatTableId,
  type ColumnDef,
  type ColumnRuleConfig,
  type ConditionalBranchConfig,
  type GeneratorType,
  type PreviewResponse,
  type ProjectConfig,
  type RollupRuleConfig,
  type TableConfig,
  type TableDef,
  type TableMode,
  type ValidationIssue,
  type ValidationQuickFix,
  type WeightedValue,
  type WeightedVariantConfig,
} from '../types';

const GENERATOR_OPTIONS: { value: GeneratorType; label: string }[] = [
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

const POPULATE_OPTIONS: { value: TableMode; label: string }[] = [
  { value: 'GENERATE', label: 'Generate synthetic rows' },
  { value: 'SKIP', label: 'Skip table (e.g., trigger-populated audit)' },
  { value: 'EXISTING_DB', label: 'Use existing rows from live DB (lookup)' },
  { value: 'SEED_FILE', label: 'Load static rows from CSV file' },
];

const START_DATE_PRESETS = [
  { label: 'Today', value: 'TODAY' },
  { label: 'Yesterday (-1d)', value: 'TODAY-1d' },
  { label: '-30d', value: 'TODAY-30d' },
  { label: '-5m', value: 'TODAY-5m' },
  { label: '-1y', value: 'TODAY-1y' },
  { label: 'Start of Year', value: 'START_OF_YEAR' },
];

const END_DATE_PRESETS = [
  { label: 'Today', value: 'TODAY' },
  { label: 'Yesterday (-1d)', value: 'TODAY-1d' },
  { label: '+30d', value: 'TODAY+30d' },
  { label: '+90d', value: 'TODAY+90d' },
  { label: '+1y', value: 'TODAY+1y' },
  { label: 'End of Year', value: 'END_OF_YEAR' },
];

function previewDynamicDate(raw?: string, allowSpel = true): { text: string; valid: boolean } | null {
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
  let cur = new Date(now.getFullYear(), now.getMonth(), now.getDate(), now.getHours(), now.getMinutes(), now.getSeconds());
  if (anchor === 'START_OF_MONTH') cur.setDate(1);
  else if (anchor === 'END_OF_MONTH') cur = new Date(now.getFullYear(), now.getMonth() + 1, 0);
  else if (anchor === 'START_OF_YEAR') cur = new Date(now.getFullYear(), 0, 1);
  else if (anchor === 'END_OF_YEAR') cur = new Date(now.getFullYear(), 11, 31);

  if (rem) {
    const termRe = /\s*([+-])\s*(\d+)\s*(years?|yrs?|y|months?|mons?|mo|m|weeks?|wks?|w|days?|d|hours?|hrs?|h|minutes?|mins?|min)?\s*/gi;
    let pos = 0;
    let m: RegExpExecArray | null;
    while ((m = termRe.exec(rem)) !== null) {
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
    }
    if (pos !== rem.length) return { text: 'Invalid offset syntax', valid: false };
  }

  const pad = (n: number) => String(n).padStart(2, '0');
  const datePart = `${cur.getFullYear()}-${pad(cur.getMonth() + 1)}-${pad(cur.getDate())}`;
  const showTime = anchor === 'NOW' || anchor === 'CURRENT_TIMESTAMP' || /\d+\s*(h|hr|hrs|hour|hours|min|mins|minute|minutes)\b/i.test(rem);
  return {
    text: showTime ? `${datePart} ${pad(cur.getHours())}:${pad(cur.getMinutes())}:${pad(cur.getSeconds())}` : datePart,
    valid: true,
  };
}

const FAKER_PRESETS = [
  'name.firstName',
  'name.lastName',
  'name.fullName',
  'internet.emailAddress',
  'company.name',
  'commerce.productName',
  'address.city',
  'address.stateAbbr',
  'address.zipCode',
  'phone.phoneNumber',
  'lorem.sentence',
  'finance.iban',
  'finance.validIban',
  'finance.luhnCard',
  'finance.routingNumber',
  'finance.cusip',
  'finance.isin',
  'healthcare.npi',
  'auto.vin',
  'id.validSsn',
  'id.testSsn',
  'id.testEin',
];

interface ColumnRulesEditorProps {
  workspace: string;
  table: TableDef;
  allTables: TableDef[];
  config: ProjectConfig;
  isDirty: boolean;
  canEdit?: boolean;
  onConfigChange: (updated: ProjectConfig) => void;
  onSaveConfig: (updated: ProjectConfig) => Promise<void>;
  onRevertConfig: () => void;
  focusRuleSection?: BusinessRuleSectionId | null;
  focusColumn?: string | null;
  onJumpToTable?: (tableKey: string, focusSection?: BusinessRuleSectionId) => void;
  validationIssues?: ValidationIssue[];
  onApplyFix?: (fix: ValidationQuickFix) => Promise<void>;
}

type ColFilter = 'all' | 'custom' | 'keys' | 'constrained';

export function ColumnRulesEditor({
  workspace,
  table,
  allTables,
  config,
  isDirty,
  canEdit = true,
  onConfigChange,
  onSaveConfig,
  onRevertConfig,
  focusRuleSection,
  focusColumn,
  onJumpToTable,
  validationIssues = [],
  onApplyFix,
}: ColumnRulesEditorProps) {
  const viewportWide = useMediaQuery('(min-width: 1200px)', true, { getInitialValueInEffect: false });
  const { ref: studioContainerRef, width: studioWidth } = useElementSize<HTMLDivElement>();
  const isWideStudio = studioWidth > 0 ? studioWidth >= 820 : Boolean(viewportWide);
  const tableKey = formatTableId(table.id);
  const existingCfg =
    config.tables?.[tableKey] ??
    config.tables?.[formatSqlTableName(table.id)] ??
    config.tables?.[table.id.name] ?? { mode: 'GENERATE', columns: {} };

  const [colSearch, setColSearch] = useState('');
  const [colFilter, setColFilter] = useState<ColFilter>('all');
  const [editingColName, setEditingColName] = useState<string | null>(() => focusColumn ?? null);
  const [focusedColName, setFocusedColName] = useState<string | null>(() => focusColumn ?? null);
  const [colCheckExpr, setColCheckExpr] = useState('');
  const [colCheckName, setColCheckName] = useState('');
  const [preview, setPreview] = useState<PreviewResponse | null>(null);
  const [previewLoading, setPreviewLoading] = useState(false);
  const [saving, setSaving] = useState(false);
  const [showAddRollupForm, setShowAddRollupForm] = useState(false);
  const [showAddScenarioForm, setShowAddScenarioForm] = useState(false);
  const previewReqRef = useRef(0);

  // Rollup form state
  const [newRollupTarget, setNewRollupTarget] = useState<string | null>(null);
  const [newRollupFn, setNewRollupFn] = useState<RollupRuleConfig['function']>('SUM');
  const [newRollupChild, setNewRollupChild] = useState<string | null>(null);
  const [newRollupChildCol, setNewRollupChildCol] = useState<string | null>(null);
  const [newRollupWhere, setNewRollupWhere] = useState<string>('');
  const [newRollupOrderBy, setNewRollupOrderBy] = useState<string | null>(null);

  // Top-level table workspace tab (Columns | Business Rules | Presets | Lookups | SCD2 | Rollups | Scenarios)
  const [advancedTab, setAdvancedTab] = useState<string>(() => (focusRuleSection ? 'invariants' : 'columns'));

  useEffect(() => {
    if (focusRuleSection) {
      setAdvancedTab('invariants');
    }
  }, [focusRuleSection]);

  useEffect(() => {
    if (focusColumn) {
      setAdvancedTab('columns');
      setEditingColName(focusColumn);
      setFocusedColName(focusColumn);
    }
  }, [focusColumn, tableKey]);

  useEffect(() => {
    setPreview(null);
    setShowAddRollupForm(false);
    setShowAddScenarioForm(false);
    if (!focusColumn) {
      setEditingColName(null);
      setFocusedColName(null);
    }
  }, [tableKey]);
  const [showAddGroupForm, setShowAddGroupForm] = useState(false);
  const [newGroupType, setNewGroupType] = useState<'PERSON_EMAIL' | 'US_ADDRESS'>('PERSON_EMAIL');
  const [grpFirst, setGrpFirst] = useState<string | null>(null);
  const [grpLast, setGrpLast] = useState<string | null>(null);
  const [grpEmail, setGrpEmail] = useState<string | null>(null);
  const [grpStreet, setGrpStreet] = useState<string | null>(null);
  const [grpCity, setGrpCity] = useState<string | null>(null);
  const [grpState, setGrpState] = useState<string | null>(null);
  const [grpZip, setGrpZip] = useState<string | null>(null);

  // Scenario form state
  const [scenName, setScenName] = useState('');
  const [scenCount, setScenCount] = useState<number>(10);
  const [scenCol, setScenCol] = useState<string | null>(null);
  const [scenVal, setScenVal] = useState('');

  // Correlated Custom Lookup CSV builder state
  const [lookupFile, setLookupFile] = useState('');
  const [lookupHeaders, setLookupHeaders] = useState<string[]>([]);
  const [lookupMapping, setLookupMapping] = useState<Record<string, string>>({});
  const [lookupWeightCol, setLookupWeightCol] = useState<string | null>(null);
  const [lookupMapTableCol, setLookupMapTableCol] = useState<string | null>(null);
  const [lookupMapCsvCol, setLookupMapCsvCol] = useState<string | null>(null);

  const tableCfg: TableConfig = {
    ...existingCfg,
    mode: existingCfg.mode ?? 'GENERATE',
    fkDistribution: existingCfg.fkDistribution ?? 'UNIFORM',
    correlatedGroups: existingCfg.correlatedGroups ?? [],
    scenarios: existingCfg.scenarios ?? [],
    rollups: existingCfg.rollups ?? [],
    lookupGroups: existingCfg.lookupGroups ?? [],
    parentCardinalityRules: existingCfg.parentCardinalityRules ?? [],
    siblingSplits: existingCfg.siblingSplits ?? [],
    exclusiveGroups: existingCfg.exclusiveGroups ?? [],
    logicalUniqueKeys: existingCfg.logicalUniqueKeys ?? [],
    rowInvariants: existingCfg.rowInvariants ?? [],
    columns: existingCfg.columns ?? {},
  };

  const pkColSet = useMemo(
    () => new Set(table.primaryKeyColumns.map((c) => c.toUpperCase())),
    [table.primaryKeyColumns]
  );
  const fkColSet = useMemo(
    () => new Set(table.foreignKeys.flatMap((fk) => fk.sourceColumns.map((c) => c.toUpperCase()))),
    [table.foreignKeys]
  );
  const correlatedByCol = useMemo(() => {
    const m = new Map<string, string>();
    for (const g of tableCfg.correlatedGroups ?? []) {
      Object.values(g.columns ?? {}).forEach((c) => m.set(c.toUpperCase(), g.type));
    }
    for (const lg of tableCfg.lookupGroups ?? []) {
      Object.keys(lg.columnMapping ?? {}).forEach((c) => m.set(c.toUpperCase(), `Lookup CSV (${lg.csvFile})`));
    }
    return m;
  }, [tableCfg.correlatedGroups, tableCfg.lookupGroups]);

  const templateNames = Object.keys(config.templates ?? {});
  const parentOptions = Array.from(
    new Set(table.foreignKeys.filter((fk) => formatTableId(fk.targetTable) !== tableKey).map((fk) => formatTableId(fk.targetTable)))
  );
  const childTables = useMemo(
    () =>
      allTables.filter((t) =>
        t.foreignKeys.some((fk) => formatTableId(fk.targetTable) === tableKey && formatTableId(t.id) !== tableKey)
      ),
    [allTables, tableKey]
  );

  const rowStrategy: 'fixed' | 'perParent' =
    tableCfg.minPerParent != null && tableCfg.maxPerParent != null ? 'perParent' : 'fixed';

  function updateTableConfig(patch: Partial<TableConfig>) {
    const nextTables = { ...config.tables };
    delete nextTables[formatSqlTableName(table.id)];
    delete nextTables[table.id.name];
    nextTables[tableKey] = { ...tableCfg, ...patch };
    onConfigChange({ ...config, tables: nextTables });
  }

  function switchRowStrategy(strategy: 'fixed' | 'perParent') {
    if (strategy === 'fixed') {
      updateTableConfig({
        rows: tableCfg.rows ?? config.defaultRows ?? 100,
        parentTable: undefined,
        minPerParent: undefined,
        maxPerParent: undefined,
      });
    } else {
      updateTableConfig({
        rows: undefined,
        parentTable: tableCfg.parentTable ?? parentOptions[0],
        minPerParent: tableCfg.minPerParent ?? 1,
        maxPerParent: tableCfg.maxPerParent ?? 3,
      });
    }
  }

  function updateColumnRule(colName: string, patch: Partial<ColumnRuleConfig>) {
    const current = tableCfg.columns?.[colName] ?? {};
    const merged: ColumnRuleConfig = { ...current, ...patch };
    const nextCols = { ...(tableCfg.columns ?? {}), [colName]: merged };
    updateTableConfig({ columns: nextCols });
  }

  function resetColumnRule(colName: string) {
    const nextCols = { ...(tableCfg.columns ?? {}) };
    delete nextCols[colName];
    updateTableConfig({ columns: nextCols });
  }

  async function handleSave() {
    setSaving(true);
    try {
      await onSaveConfig(config);
    } finally {
      setSaving(false);
    }
  }

  async function handlePreview() {
    setPreviewLoading(true);
    try {
      const res = await api.previewTable(workspace, tableKey, 8, config);
      setPreview(res);
    } catch (e) {
      notifications.show({ title: 'Preview failed', message: String(e), color: 'red' });
    } finally {
      setPreviewLoading(false);
    }
  }

  function summarizeRule(col: ColumnDef, rule: ColumnRuleConfig) {
    return summarizeColumnRule(col, rule, table, fkColSet, correlatedByCol);
  }

  const filteredColumns = useMemo(() => {
    const q = colSearch.trim().toLowerCase();
    return table.columns.filter((col) => {
      if (q && !col.name.toLowerCase().includes(q) && !col.rawSqlType.toLowerCase().includes(q)) {
        return false;
      }
      const rule = tableCfg.columns?.[col.name];
      const hasCustom = Boolean(rule && (rule.type && rule.type !== 'AUTO' || rule.template || (rule.nullRate ?? 0) > 0));
      const isKey = pkColSet.has(col.name.toUpperCase()) || fkColSet.has(col.name.toUpperCase());
      const hasCheck = table.checkConstraints.some((c) => c.columnName?.toUpperCase() === col.name.toUpperCase());
      if (colFilter === 'custom') return hasCustom || correlatedByCol.has(col.name.toUpperCase());
      if (colFilter === 'keys') return isKey;
      if (colFilter === 'constrained') return hasCheck;
      return true;
    });
  }, [table.columns, table.checkConstraints, tableCfg.columns, colSearch, colFilter, pkColSet, fkColSet, correlatedByCol]);

  const editingCol = editingColName ? table.columns.find((c) => c.name === editingColName) ?? null : null;
  const editingRule: ColumnRuleConfig = editingCol ? tableCfg.columns?.[editingCol.name] ?? {} : {};
  const liveConfigSignature = useMemo(() => JSON.stringify(tableCfg), [tableCfg]);

  // Real-time debounced sample preview whenever a column is open in the Live Inspector
  useEffect(() => {
    if (!editingColName) return;
    const reqId = ++previewReqRef.current;
    const timer = window.setTimeout(async () => {
      setPreviewLoading(true);
      try {
        const res = await api.previewTable(workspace, tableKey, 6, config);
        if (previewReqRef.current === reqId) {
          setPreview(res);
        }
      } catch {
        // Silent background preview fallback; explicit Preview button surfaces errors
      } finally {
        if (previewReqRef.current === reqId) {
          setPreviewLoading(false);
        }
      }
    }, 360);
    return () => window.clearTimeout(timer);
  }, [editingColName, workspace, tableKey, liveConfigSignature]);

  // Keyboard-first column navigation (j/k or ArrowDown/ArrowUp, Enter to inspect, Esc to close)
  useEffect(() => {
    if (advancedTab !== 'columns') return;
    const editableCols = filteredColumns.filter(
      (c) => canEdit && !c.systemManaged && !fkColSet.has(c.name.toUpperCase())
    );
    if (editableCols.length === 0) return;

    function onKeyDown(e: KeyboardEvent) {
      const target = e.target as HTMLElement | null;
      const tag = target?.tagName;
      const inputType = tag === 'INPUT' ? (target as HTMLInputElement).type : '';
      if (
        (tag === 'INPUT' && !['radio', 'checkbox', 'button'].includes(inputType)) ||
        tag === 'TEXTAREA' ||
        tag === 'SELECT' ||
        target?.isContentEditable ||
        target?.closest('.cm-content')
      ) {
        return;
      }
      if (e.metaKey || e.ctrlKey || e.altKey) return;

      if (e.key === 'Escape' && editingColName) {
        e.preventDefault();
        setEditingColName(null);
        return;
      }
      if (e.key === 'j' || e.key === 'ArrowDown' || e.key === 'k' || e.key === 'ArrowUp') {
        e.preventDefault();
        const curName = editingColName ?? focusedColName;
        const curIdx = curName ? editableCols.findIndex((c) => c.name === curName) : -1;
        const delta = e.key === 'j' || e.key === 'ArrowDown' ? 1 : -1;
        const nextIdx = curIdx < 0 ? 0 : (curIdx + delta + editableCols.length) % editableCols.length;
        const nextName = editableCols[nextIdx].name;
        setFocusedColName(nextName);
        if (editingColName) {
          setEditingColName(nextName);
        }
        return;
      }
      if (e.key === 'Enter' && !editingColName && focusedColName) {
        e.preventDefault();
        setEditingColName(focusedColName);
      }
    }

    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [advancedTab, filteredColumns, canEdit, fkColSet, editingColName, focusedColName]);

  function renderDrawerRuleControls(col: ColumnDef, rule: ColumnRuleConfig) {
    const type = rule.type ?? 'AUTO';
    switch (type) {
      case 'PATTERN':
        return (
          <Stack gap="xs">
            <TextInput
              label="Pattern Mask"
              description="Use # for digit (0-9), ? for uppercase letter (A-Z), @ for lowercase, * for alphanumeric"
              placeholder="CUST-#####"
              ff="monospace"
              value={rule.mask ?? ''}
              onChange={(e) => updateColumnRule(col.name, { mask: e.currentTarget.value })}
            />
            <Group gap={6}>
              {['CUST-#####', 'ORD-######', 'ACC-####-????', '###-###-####', '#########'].map((preset) => (
                <Badge
                  key={preset}
                  size="sm"
                  variant="outline"
                  color="indigo"
                  style={{ cursor: 'pointer' }}
                  onClick={() => updateColumnRule(col.name, { mask: preset })}
                >
                  {preset}
                </Badge>
              ))}
            </Group>
          </Stack>
        );
      case 'REGEX':
        return (
          <TextInput
            label="Regular Expression"
            placeholder="[A-Z]{3}-[0-9]{6}"
            ff="monospace"
            value={rule.regex ?? ''}
            onChange={(e) => updateColumnRule(col.name, { regex: e.currentTarget.value })}
          />
        );
      case 'SEQUENCE':
        return (
          <Stack gap="xs">
            <SimpleGrid cols={2}>
              <NumberInput
                label="Start"
                value={rule.start ?? 1}
                onChange={(v) => updateColumnRule(col.name, { start: Number(v) || 1 })}
              />
              <NumberInput
                label="Step"
                value={rule.step ?? 1}
                onChange={(v) => updateColumnRule(col.name, { step: Number(v) || 1 })}
              />
            </SimpleGrid>
            <TextInput
              label="String Format (Java printf)"
              placeholder="%09d"
              ff="monospace"
              value={rule.format ?? ''}
              onChange={(e) => updateColumnRule(col.name, { format: e.currentTarget.value })}
            />
          </Stack>
        );
      case 'STRING':
        return (
          <Stack gap="xs">
            <SimpleGrid cols={2}>
              <NumberInput
                label="Min Length"
                min={1}
                value={rule.minLength ?? 4}
                onChange={(v) => updateColumnRule(col.name, { minLength: Number(v) || 1 })}
              />
              <NumberInput
                label="Max Length"
                min={1}
                value={rule.maxLength ?? col.length ?? 16}
                onChange={(v) => updateColumnRule(col.name, { maxLength: Number(v) || 16 })}
              />
            </SimpleGrid>
            <Select
              label="Character Set"
              data={['ALPHANUMERIC', 'ALPHANUMERIC_UPPER', 'NUMERIC', 'ALPHA', 'UPPERCASE', 'LOWERCASE']}
              value={rule.charset ?? 'ALPHANUMERIC'}
              onChange={(v) => updateColumnRule(col.name, { charset: v ?? 'ALPHANUMERIC' })}
            />
          </Stack>
        );
      case 'CODE_SET': {
        const values: WeightedValue[] = rule.values ?? [{ value: 'ACTIVE', weight: 70 }, { value: 'INACTIVE', weight: 30 }];
        const totalWeight = values.reduce((acc, v) => acc + Math.max(1, v.weight || 1), 0);
        const setValues = (next: WeightedValue[]) => updateColumnRule(col.name, { values: next });
        return (
          <Stack gap="xs">
            <Group justify="space-between">
              <Text size="sm" fw={500}>
                Allowed Values &amp; Weights
              </Text>
              <Button
                size="compact-xs"
                variant="light"
                leftSection={<Plus size={12} />}
                onClick={() => setValues([...values, { value: 'NEW_CODE', weight: 10 }])}
              >
                Add Code
              </Button>
            </Group>
            {values.map((wv, idx) => {
              const pct = totalWeight > 0 ? Math.round((Math.max(1, wv.weight || 1) / totalWeight) * 100) : 0;
              return (
                <Group key={idx} gap="xs" wrap="nowrap">
                  <TextInput
                    size="xs"
                    flex={1}
                    value={wv.value}
                    onChange={(e) => {
                      const next = [...values];
                      next[idx] = { ...wv, value: e.currentTarget.value };
                      setValues(next);
                    }}
                  />
                  <NumberInput
                    size="xs"
                    w={74}
                    min={1}
                    value={wv.weight}
                    onChange={(v) => {
                      const next = [...values];
                      next[idx] = { ...wv, weight: Number(v) || 1 };
                      setValues(next);
                    }}
                  />
                  <Badge size="xs" variant="light" color="gray" w={44}>
                    {pct}%
                  </Badge>
                  <ActionIcon className="sdg-danger-hover"
                    size="sm"
                    variant="subtle"
                    color="gray"
                    disabled={values.length <= 1}
                    onClick={() => setValues(values.filter((_, i) => i !== idx))}
                  >
                    <Trash2 size={13} />
                  </ActionIcon>
                </Group>
              );
            })}
          </Stack>
        );
      }
      case 'RANGE':
        if (col.logicalType === 'DATE' || col.logicalType === 'TIMESTAMP') {
          const startVal = rule.startDate ?? '2022-01-01';
          const endVal = rule.endDate ?? '2026-12-31';
          const startPrev = previewDynamicDate(startVal, true);
          const endPrev = previewDynamicDate(endVal, true);
          return (
            <Stack gap="sm">
              <SimpleGrid cols={2}>
                <Stack gap={4}>
                  <TextInput
                    label="Start Date"
                    placeholder="2024-01-01, TODAY-5m, or #parent['col']"
                    ff="monospace"
                    value={startVal}
                    error={startPrev && !startPrev.valid ? startPrev.text : undefined}
                    description={startPrev?.valid ? `Resolves to → ${startPrev.text}` : undefined}
                    onChange={(e) => updateColumnRule(col.name, { startDate: e.currentTarget.value })}
                  />
                  <Group gap={4} wrap="wrap">
                    {START_DATE_PRESETS.map((p) => (
                      <Badge
                        key={p.value}
                        size="xs"
                        variant={rule.startDate === p.value ? 'filled' : 'light'}
                        color={rule.startDate === p.value ? 'indigo' : 'gray'}
                        style={{ cursor: 'pointer' }}
                        onClick={() => updateColumnRule(col.name, { startDate: p.value })}
                      >
                        {p.label}
                      </Badge>
                    ))}
                  </Group>
                </Stack>
                <Stack gap={4}>
                  <TextInput
                    label="End Date"
                    placeholder="TODAY, TODAY+30d, or #fk['col']['attr']"
                    ff="monospace"
                    value={endVal}
                    error={endPrev && !endPrev.valid ? endPrev.text : undefined}
                    description={endPrev?.valid ? `Resolves to → ${endPrev.text}` : undefined}
                    onChange={(e) => updateColumnRule(col.name, { endDate: e.currentTarget.value })}
                  />
                  <Group gap={4} wrap="wrap">
                    {END_DATE_PRESETS.map((p) => (
                      <Badge
                        key={p.value}
                        size="xs"
                        variant={rule.endDate === p.value ? 'filled' : 'light'}
                        color={rule.endDate === p.value ? 'indigo' : 'gray'}
                        style={{ cursor: 'pointer' }}
                        onClick={() => updateColumnRule(col.name, { endDate: p.value })}
                      >
                        {p.label}
                      </Badge>
                    ))}
                  </Group>
                </Stack>
              </SimpleGrid>
              <SeasonalDateEditor
                col={col}
                rule={rule}
                onPatch={(patch) => updateColumnRule(col.name, patch)}
              />
              <Text size="xs" c="dimmed">
                Supports fixed dates (<code>2025-01-01</code>), relative offsets (<code>TODAY-1d</code>,{' '}
                <code>TODAY-5m</code>, <code>TODAY+30d</code>, <code>NOW-24h</code>, <code>START_OF_MONTH-3m</code>),
                and parent/FK references (<code>#parent[&apos;col&apos;]</code>, <code>#fk[&apos;fk_col&apos;][&apos;col&apos;]</code>).
              </Text>
            </Stack>
          );
        }
        return (
          <NumericCurveEditor
            col={col}
            rule={rule}
            onPatch={(patch) => updateColumnRule(col.name, patch)}
          />
        );
      case 'RELATIVE_DATE':
        return (
          <Stack gap="xs">
            <Select
              label="After Column"
              data={table.columns.filter((c) => c.name !== col.name).map((c) => c.name)}
              value={rule.afterColumn ?? null}
              onChange={(v) => updateColumnRule(col.name, { afterColumn: v ?? undefined })}
            />
            <SimpleGrid cols={2}>
              <NumberInput
                label="Min Days After"
                value={rule.minDays ?? 1}
                onChange={(v) => updateColumnRule(col.name, { minDays: Number(v) || 0 })}
              />
              <NumberInput
                label="Max Days After"
                value={rule.maxDays ?? 30}
                onChange={(v) => updateColumnRule(col.name, { maxDays: Number(v) || 1 })}
              />
            </SimpleGrid>
            <Select
              size="xs"
              label={
                <Group gap={6} display="inline-flex">
                  <span>Gap Curve (how lags cluster)</span>
                  <RuleExamplePopover ruleId="date-lag-curve" />
                </Group>
              }
              data={[
                { value: 'UNIFORM', label: 'Flat (Uniform)' },
                { value: 'EXPONENTIAL', label: 'Quick then tapering (Exponential)' },
                { value: 'LOG_NORMAL', label: 'Typical lag + long tail (Log-Normal)' },
                { value: 'NORMAL', label: 'Bell curve around typical lag (Normal)' },
              ]}
              value={rule.distribution ?? 'UNIFORM'}
              onChange={(v) =>
                updateColumnRule(col.name, {
                  distribution:
                    !v || v === 'UNIFORM' ? undefined : (v as ColumnRuleConfig['distribution']),
                })
              }
            />
            {rule.distribution && rule.distribution !== 'UNIFORM' && (
              <SimpleGrid cols={2}>
                <NumberInput
                  size="xs"
                  label="Median Days (opt)"
                  placeholder="Auto"
                  min={rule.minDays ?? 0}
                  max={rule.maxDays ?? 30}
                  value={rule.median ?? ''}
                  onChange={(v) => updateColumnRule(col.name, { median: v === '' ? undefined : Number(v) })}
                />
                <NumberInput
                  size="xs"
                  label="P90 Days (opt)"
                  placeholder="Auto"
                  min={rule.minDays ?? 0}
                  max={rule.maxDays ?? 30}
                  value={rule.p90 ?? ''}
                  onChange={(v) => updateColumnRule(col.name, { p90: v === '' ? undefined : Number(v) })}
                />
              </SimpleGrid>
            )}
            <Switch
              size="xs"
              label="Business days only (snap weekends to Mon)"
              checked={Boolean(rule.businessDaysOnly)}
              onChange={(e) => updateColumnRule(col.name, { businessDaysOnly: e.currentTarget.checked })}
            />
          </Stack>
        );
      case 'LEGACY_DATE': {
        const legStartPrev = previewDynamicDate(rule.startDate ?? '2020-01-01');
        const legEndPrev = previewDynamicDate(rule.endDate ?? 'TODAY');
        const isNumericCol = ['INTEGER', 'BIGINT', 'DECIMAL'].includes(col.logicalType);
        const fmt = (rule.format ?? 'yyyyMMdd').trim();
        const dropsLeadingZero = isNumericCol && /^[Md]/.test(fmt);
        return (
          <Stack gap="xs">
            <TextInput
              label="Format Pattern"
              placeholder="yyyyMMdd"
              ff="monospace"
              value={rule.format ?? 'yyyyMMdd'}
              onChange={(e) => updateColumnRule(col.name, { format: e.currentTarget.value })}
            />
            {dropsLeadingZero && (
              <Alert variant="light" color="orange" py={6} px="xs">
                <Text size="xs">
                  <strong>Leading zero note:</strong> <code>{col.name}</code> is numeric (<code>{col.rawSqlType}</code>),
                  so values like <code>07252021</code> become <code>7252021</code>. Use <code>yyyyMMdd</code> for numeric
                  dates, or a <code>CHAR(8)</code>/<code>VARCHAR</code> column if leading zeros must be preserved.
                </Text>
              </Alert>
            )}
            <SimpleGrid cols={2}>
              <TextInput
                label="Start Date (ISO or TODAY-5m)"
                ff="monospace"
                value={rule.startDate ?? '2020-01-01'}
                error={legStartPrev && !legStartPrev.valid ? legStartPrev.text : undefined}
                description={legStartPrev?.valid ? `→ ${legStartPrev.text}` : undefined}
                onChange={(e) => updateColumnRule(col.name, { startDate: e.currentTarget.value })}
              />
              <TextInput
                label="End Date (ISO or TODAY)"
                ff="monospace"
                value={rule.endDate ?? 'TODAY'}
                error={legEndPrev && !legEndPrev.valid ? legEndPrev.text : undefined}
                description={legEndPrev?.valid ? `→ ${legEndPrev.text}` : undefined}
                onChange={(e) => updateColumnRule(col.name, { endDate: e.currentTarget.value })}
              />
            </SimpleGrid>
            <Switch
              size="xs"
              label="Business days only (Mon–Fri)"
              checked={Boolean(rule.businessDaysOnly)}
              onChange={(e) => updateColumnRule(col.name, { businessDaysOnly: e.currentTarget.checked })}
            />
          </Stack>
        );
      }
      case 'PAYLOAD':
        return (
          <Stack gap="xs">
            <Select
              label="Format"
              data={['JSON', 'XML']}
              value={rule.payloadFormat ?? 'JSON'}
              onChange={(v) => updateColumnRule(col.name, { payloadFormat: v ?? 'JSON' })}
            />
            <TextInput
              label="Template"
              description="Supports {{enum:A,B}}, {{int:1,99}}, {{uuid}}, {{date}}, {{row.colName}}"
              ff="monospace"
              value={rule.payloadTemplate ?? '{"channel":"{{enum:WEB,APP}}","ref":"{{uuid}}"}'}
              onChange={(e) => updateColumnRule(col.name, { payloadTemplate: e.currentTarget.value })}
            />
          </Stack>
        );
      case 'FAKER':
        return (
          <Select
            label="Datafaker Provider"
            searchable
            data={FAKER_PRESETS}
            value={rule.provider ?? 'name.fullName'}
            onChange={(v) => updateColumnRule(col.name, { provider: v ?? 'name.fullName' })}
          />
        );
      case 'CONDITIONAL': {
        const otherCols = table.columns.filter((c) => c.name !== col.name && !c.systemManaged).map((c) => c.name);
        const elseMode = rule.elseRule ? rule.elseRule.type ?? 'CONSTANT' : 'NULL';
        // Normalize legacy single (when + thenRule) seamlessly into multi-branch cases[]
        const branches: ConditionalBranchConfig[] =
          rule.cases && rule.cases.length > 0
            ? rule.cases
            : [{ when: rule.when ?? '', thenRule: rule.thenRule }];

        const saveBranches = (nextBranches: ConditionalBranchConfig[]) => {
          updateColumnRule(col.name, {
            cases: nextBranches,
            when: undefined,
            thenRule: undefined,
          });
        };

        const renderSubRule = (
          label: string,
          color: string,
          branchRule: ColumnRuleConfig | undefined,
          onUpdateBranch: (next: ColumnRuleConfig | undefined) => void
        ) => {
          const branchMode = branchRule ? branchRule.type ?? 'CONSTANT' : 'NULL';
          return (
            <Stack gap={6} p="xs" style={{ border: '1px solid var(--sdg-border)', borderRadius: 8 }}>
              <Group justify="space-between">
                <Badge size="xs" color={color} variant="light">
                  {label}
                </Badge>
                <Select
                  size="xs"
                  w={190}
                  data={[
                    { value: 'NULL', label: 'Leave NULL' },
                    { value: 'CONSTANT', label: 'Fixed / Dynamic Value' },
                    { value: 'RANGE', label: 'Number / Date Range' },
                    { value: 'PATTERN', label: 'Pattern Mask' },
                    { value: 'RELATIVE_DATE', label: 'Relative Date' },
                    { value: 'AUTO', label: 'Auto (Smart Default)' },
                  ]}
                  value={branchMode}
                  onChange={(v) => {
                    if (!v || v === 'NULL') onUpdateBranch(undefined);
                    else if (v === 'CONSTANT') onUpdateBranch({ type: 'CONSTANT', constantValue: '' });
                    else if (v === 'PATTERN') onUpdateBranch({ type: 'PATTERN', mask: 'REF-####' });
                    else if (v === 'RANGE')
                      onUpdateBranch(
                        col.logicalType === 'DATE' || col.logicalType === 'TIMESTAMP'
                          ? { type: 'RANGE', startDate: 'TODAY-30d', endDate: 'TODAY' }
                          : { type: 'RANGE', min: 0, max: 100 }
                      );
                    else if (v === 'RELATIVE_DATE')
                      onUpdateBranch({ type: 'RELATIVE_DATE', afterColumn: otherCols[0], minDays: 1, maxDays: 30 });
                    else onUpdateBranch({ type: 'AUTO' });
                  }}
                />
              </Group>
              {branchRule?.type === 'CONSTANT' && (
                <TextInput
                  size="xs"
                  placeholder={col.logicalType === 'DATE' || col.logicalType === 'TIMESTAMP' ? 'TODAY-1d or 2026-01-01' : 'Fixed value'}
                  ff="monospace"
                  value={String(branchRule.constantValue ?? '')}
                  onChange={(e) => onUpdateBranch({ ...branchRule, constantValue: e.currentTarget.value })}
                />
              )}
              {branchRule?.type === 'PATTERN' && (
                <TextInput
                  size="xs"
                  placeholder="CUST-#####"
                  ff="monospace"
                  value={branchRule.mask ?? ''}
                  onChange={(e) => onUpdateBranch({ ...branchRule, mask: e.currentTarget.value })}
                />
              )}
              {branchRule?.type === 'RANGE' &&
                (col.logicalType === 'DATE' || col.logicalType === 'TIMESTAMP' ? (
                  <SimpleGrid cols={2}>
                    <TextInput
                      size="xs"
                      label="Start"
                      ff="monospace"
                      value={branchRule.startDate ?? 'TODAY-30d'}
                      onChange={(e) => onUpdateBranch({ ...branchRule, startDate: e.currentTarget.value })}
                    />
                    <TextInput
                      size="xs"
                      label="End"
                      ff="monospace"
                      value={branchRule.endDate ?? 'TODAY'}
                      onChange={(e) => onUpdateBranch({ ...branchRule, endDate: e.currentTarget.value })}
                    />
                  </SimpleGrid>
                ) : (
                  <SimpleGrid cols={2}>
                    <NumberInput
                      size="xs"
                      label="Min"
                      value={branchRule.min ?? 0}
                      onChange={(v) => onUpdateBranch({ ...branchRule, min: Number(v) })}
                    />
                    <NumberInput
                      size="xs"
                      label="Max"
                      value={branchRule.max ?? 100}
                      onChange={(v) => onUpdateBranch({ ...branchRule, max: Number(v) })}
                    />
                  </SimpleGrid>
                ))}
              {branchRule?.type === 'RELATIVE_DATE' && (
                <Group grow>
                  <Select
                    size="xs"
                    label="After"
                    data={otherCols}
                    value={branchRule.afterColumn ?? null}
                    onChange={(v) => onUpdateBranch({ ...branchRule, afterColumn: v ?? undefined })}
                  />
                  <NumberInput
                    size="xs"
                    label="Min Days"
                    value={branchRule.minDays ?? 1}
                    onChange={(v) => onUpdateBranch({ ...branchRule, minDays: Number(v) || 0 })}
                  />
                  <NumberInput
                    size="xs"
                    label="Max Days"
                    value={branchRule.maxDays ?? 30}
                    onChange={(v) => onUpdateBranch({ ...branchRule, maxDays: Number(v) || 1 })}
                  />
                </Group>
              )}
            </Stack>
          );
        };

        return (
          <Stack gap="xs">
            {branches.map((br, bi) => (
              <Card key={bi} withBorder p="xs" radius="sm">
                <Stack gap="xs">
                  <Group justify="space-between">
                    <Badge size="xs" color="gray" variant="filled">
                      {bi === 0 ? 'IF (Branch 1)' : `ELSE IF (Branch ${bi + 1})`}
                    </Badge>
                    {branches.length > 1 && (
                      <ActionIcon className="sdg-danger-hover"
                        size="xs"
                        variant="subtle"
                        color="gray"
                        aria-label="Remove branch"
                        onClick={() => saveBranches(branches.filter((_, idx) => idx !== bi))}
                      >
                        <Trash2 size={12} />
                      </ActionIcon>
                    )}
                  </Group>
                  <VisualConditionBuilder
                    variable="row"
                    columns={otherCols}
                    compareColumns={otherCols}
                    value={br.when}
                    onChange={(nextWhen) =>
                      saveBranches(branches.map((item, idx) => (idx === bi ? { ...item, when: nextWhen } : item)))
                    }
                    label="Condition"
                    placeholderValue="e.g. 750 or ACTIVE"
                  />
                  {renderSubRule('THEN generate', 'teal', br.thenRule, (nextRule) =>
                    saveBranches(branches.map((item, idx) => (idx === bi ? { ...item, thenRule: nextRule } : item)))
                  )}
                </Stack>
              </Card>
            ))}

            <Button
              size="xs"
              variant="light"
              color="gray"
              leftSection={<Plus size={12} />}
              onClick={() => saveBranches([...branches, { when: '', thenRule: { type: 'RANGE', min: 0, max: 100 } }])}
            >
              Add Else If Branch
            </Button>

            {renderSubRule(
              elseMode === 'NULL' ? 'ELSE (Default — Leave NULL)' : 'ELSE (Default when no branch matches)',
              'gray',
              rule.elseRule,
              (next) => updateColumnRule(col.name, { elseRule: next })
            )}
          </Stack>
        );
      }
      case 'WEIGHTED_MIX': {
        const otherCols = table.columns.filter((c) => c.name !== col.name && !c.systemManaged).map((c) => c.name);
        const variants: WeightedVariantConfig[] =
          rule.variants && rule.variants.length > 0
            ? rule.variants
            : [
                {
                  label: 'Normal',
                  weight: 80,
                  rule:
                    col.logicalType === 'DATE' || col.logicalType === 'TIMESTAMP'
                      ? { type: 'RANGE', startDate: 'TODAY-90d', endDate: 'TODAY' }
                      : { type: 'RANGE', min: 10, max: 500 },
                },
                {
                  label: 'Outlier',
                  weight: 20,
                  rule:
                    col.logicalType === 'DATE' || col.logicalType === 'TIMESTAMP'
                      ? { type: 'RANGE', startDate: 'TODAY-2y', endDate: 'TODAY-91d' }
                      : { type: 'RANGE', min: 5000, max: 50000 },
                },
              ];
        const totalWeight = variants.reduce((acc, v) => acc + Math.max(1, v.weight ?? 1), 0) || 1;
        const saveVariants = (next: WeightedVariantConfig[]) => updateColumnRule(col.name, { variants: next });

        return (
          <Stack gap="xs">
            <Text size="xs" c="dimmed">
              Combine 2+ generators on the same column by percentage weight (e.g., 80% normal retail amounts + 20% wholesale outliers).
            </Text>
            {variants.map((v, vi) => {
              const pct = Math.round((Math.max(1, v.weight ?? 1) / totalWeight) * 100);
              const subType = v.rule?.type ?? 'RANGE';
              const updateSub = (nextRule: ColumnRuleConfig) =>
                saveVariants(variants.map((item, idx) => (idx === vi ? { ...item, rule: nextRule } : item)));
              return (
                <Card key={vi} withBorder p="xs" radius="sm">
                  <Stack gap="xs">
                    <Group justify="space-between" wrap="nowrap">
                      <Group gap="xs" wrap="nowrap" style={{ flex: 1 }}>
                        <Badge size="xs" color="gray" variant="filled">
                          {pct}%
                        </Badge>
                        <TextInput
                          size="xs"
                          placeholder={`Mix ${vi + 1}`}
                          value={v.label ?? ''}
                          onChange={(e) =>
                            saveVariants(variants.map((item, idx) => (idx === vi ? { ...item, label: e.currentTarget.value } : item)))
                          }
                          style={{ flex: 1 }}
                        />
                        <NumberInput
                          size="xs"
                          w={76}
                          min={1}
                          value={v.weight ?? 1}
                          onChange={(val) =>
                            saveVariants(variants.map((item, idx) => (idx === vi ? { ...item, weight: Math.max(1, Number(val) || 1) } : item)))
                          }
                        />
                      </Group>
                      {variants.length > 1 && (
                        <ActionIcon className="sdg-danger-hover"
                          size="xs"
                          variant="subtle"
                          color="gray"
                          aria-label="Remove variant"
                          onClick={() => saveVariants(variants.filter((_, idx) => idx !== vi))}
                        >
                          <Trash2 size={12} />
                        </ActionIcon>
                      )}
                    </Group>

                    <Select
                      size="xs"
                      label="Generator for this slice"
                      data={[
                        { value: 'RANGE', label: 'Number / Date Range' },
                        { value: 'CONSTANT', label: 'Fixed / Dynamic Value' },
                        { value: 'PATTERN', label: 'Pattern Mask' },
                        { value: 'FAKER', label: 'Faker Preset' },
                        { value: 'RELATIVE_DATE', label: 'Relative Date' },
                        { value: 'AUTO', label: 'Auto (Smart Default)' },
                      ]}
                      value={subType}
                      onChange={(nextType) => {
                        if (nextType === 'CONSTANT') updateSub({ type: 'CONSTANT', constantValue: '' });
                        else if (nextType === 'PATTERN') updateSub({ type: 'PATTERN', mask: 'ACC-####' });
                        else if (nextType === 'FAKER') updateSub({ type: 'FAKER', provider: 'internet.emailAddress' });
                        else if (nextType === 'RELATIVE_DATE') updateSub({ type: 'RELATIVE_DATE', afterColumn: otherCols[0], minDays: 1, maxDays: 30 });
                        else if (nextType === 'RANGE')
                          updateSub(
                            col.logicalType === 'DATE' || col.logicalType === 'TIMESTAMP'
                              ? { type: 'RANGE', startDate: 'TODAY-30d', endDate: 'TODAY' }
                              : { type: 'RANGE', min: 0, max: 100 }
                          );
                        else updateSub({ type: 'AUTO' });
                      }}
                    />

                    {v.rule?.type === 'RANGE' &&
                      (col.logicalType === 'DATE' || col.logicalType === 'TIMESTAMP' ? (
                        <SimpleGrid cols={2}>
                          <TextInput size="xs" label="Start" ff="monospace" value={v.rule.startDate ?? 'TODAY-30d'} onChange={(e) => updateSub({ ...v.rule!, startDate: e.currentTarget.value })} />
                          <TextInput size="xs" label="End" ff="monospace" value={v.rule.endDate ?? 'TODAY'} onChange={(e) => updateSub({ ...v.rule!, endDate: e.currentTarget.value })} />
                        </SimpleGrid>
                      ) : (
                        <SimpleGrid cols={2}>
                          <NumberInput size="xs" label="Min" value={v.rule.min ?? 0} onChange={(val) => updateSub({ ...v.rule!, min: Number(val) })} />
                          <NumberInput size="xs" label="Max" value={v.rule.max ?? 100} onChange={(val) => updateSub({ ...v.rule!, max: Number(val) })} />
                        </SimpleGrid>
                      ))}
                    {v.rule?.type === 'CONSTANT' && (
                      <TextInput size="xs" placeholder="Fixed value" ff="monospace" value={String(v.rule.constantValue ?? '')} onChange={(e) => updateSub({ ...v.rule!, constantValue: e.currentTarget.value })} />
                    )}
                    {v.rule?.type === 'PATTERN' && (
                      <TextInput size="xs" placeholder="CUST-#####" ff="monospace" value={v.rule.mask ?? ''} onChange={(e) => updateSub({ ...v.rule!, mask: e.currentTarget.value })} />
                    )}
                    {v.rule?.type === 'FAKER' && (
                      <Select size="xs" searchable data={FAKER_PRESETS} value={v.rule.provider ?? 'internet.emailAddress'} onChange={(val) => updateSub({ ...v.rule!, provider: val ?? 'internet.emailAddress' })} />
                    )}
                    {v.rule?.type === 'RELATIVE_DATE' && (
                      <Group grow>
                        <Select size="xs" label="After" data={otherCols} value={v.rule.afterColumn ?? null} onChange={(val) => updateSub({ ...v.rule!, afterColumn: val ?? undefined })} />
                        <NumberInput size="xs" label="Min d" value={v.rule.minDays ?? 1} onChange={(val) => updateSub({ ...v.rule!, minDays: Number(val) || 0 })} />
                        <NumberInput size="xs" label="Max d" value={v.rule.maxDays ?? 30} onChange={(val) => updateSub({ ...v.rule!, maxDays: Number(val) || 1 })} />
                      </Group>
                    )}
                  </Stack>
                </Card>
              );
            })}
            <Button
              size="xs"
              variant="light"
              color="gray"
              leftSection={<Plus size={12} />}
              onClick={() =>
                saveVariants([
                  ...variants,
                  { label: `Slice ${variants.length + 1}`, weight: 10, rule: { type: 'RANGE', min: 0, max: 100 } },
                ])
              }
            >
              Add Weighted Slice
            </Button>
          </Stack>
        );
      }
      case 'COMPUTED':
        return (
          <Stack gap="xs">
            <TextInput
              label="SpEL Formula Expression"
              description="Click any column badge below to insert it into the formula"
              placeholder="#row['quantity'] * #row['unit_price']"
              ff="monospace"
              value={rule.expression ?? ''}
              onChange={(e) => updateColumnRule(col.name, { expression: e.currentTarget.value })}
            />
            <Group gap={5} wrap="wrap">
              {table.columns
                .filter((c) => c.name !== col.name)
                .map((c) => (
                  <Badge
                    key={c.name}
                    size="xs"
                    variant="light"
                    color="orange"
                    style={{ cursor: 'pointer' }}
                    onClick={() =>
                      updateColumnRule(col.name, {
                        expression: `${rule.expression ? rule.expression + ' ' : ''}#row['${c.name}']`,
                      })
                    }
                  >
                    + {c.name}
                  </Badge>
                ))}
            </Group>
          </Stack>
        );
      case 'CONSTANT': {
        const isDateCol = col.logicalType === 'DATE' || col.logicalType === 'TIMESTAMP';
        const constPrev = isDateCol ? previewDynamicDate(String(rule.constantValue ?? ''), false) : null;
        return (
          <Stack gap={6}>
            <TextInput
              label={isDateCol ? 'Fixed Date / Dynamic Expression' : 'Fixed Value'}
              placeholder={isDateCol ? 'TODAY-1d, TODAY-5m, NOW, or 2026-01-01' : undefined}
              ff={isDateCol ? 'monospace' : undefined}
              value={String(rule.constantValue ?? '')}
              error={constPrev && !constPrev.valid ? constPrev.text : undefined}
              description={constPrev?.valid ? `Resolves to → ${constPrev.text}` : undefined}
              onChange={(e) => updateColumnRule(col.name, { constantValue: e.currentTarget.value })}
            />
            {isDateCol && (
              <Group gap={4} wrap="wrap">
                {['TODAY', 'TODAY-1d', 'TODAY-30d', 'TODAY-5m', 'TODAY-1y', 'TODAY+30d', 'NOW'].map((expr) => (
                  <Badge
                    key={expr}
                    size="xs"
                    variant={String(rule.constantValue ?? '') === expr ? 'filled' : 'light'}
                    color="indigo"
                    style={{ cursor: 'pointer' }}
                    onClick={() => updateColumnRule(col.name, { constantValue: expr })}
                  >
                    {expr}
                  </Badge>
                ))}
              </Group>
            )}
          </Stack>
        );
      }
      default:
        return (
          <Alert color="gray" variant="light">
            SDG will automatically synthesize realistic {col.logicalType} values while respecting any database CHECK / ENUM constraints and column name heuristics.
          </Alert>
        );
    }
  }

  const allColNames = table.columns.filter((c) => !c.identity && !c.computed && !c.temporal).map((c) => c.name);
  const numericTargetCols = table.columns
    .filter((c) => !c.identity && !c.computed && !c.temporal && ['DECIMAL', 'DOUBLE', 'INTEGER', 'BIGINT'].includes(c.logicalType))
    .map((c) => c.name);
  const selectedChildDef = childTables.find((t) => formatTableId(t.id) === newRollupChild) ?? null;
  const numericChildCols = (selectedChildDef?.columns ?? [])
    .filter((c) => ['DECIMAL', 'DOUBLE', 'INTEGER', 'BIGINT'].includes(c.logicalType))
    .map((c) => c.name);

  function handleAddCorrelatedGroup() {
    const cols: Record<string, string> = {};
    if (newGroupType === 'PERSON_EMAIL') {
      if (grpFirst) cols.firstName = grpFirst;
      if (grpLast) cols.lastName = grpLast;
      if (grpEmail) cols.email = grpEmail;
    } else {
      if (grpStreet) cols.street = grpStreet;
      if (grpCity) cols.city = grpCity;
      if (grpState) cols.state = grpState;
      if (grpZip) cols.zip = grpZip;
    }
    if (Object.keys(cols).length < 2) {
      notifications.show({ title: 'Pick at least 2 columns', message: 'A correlated group links 2 or more columns together.', color: 'orange' });
      return;
    }
    updateTableConfig({
      correlatedGroups: [...(tableCfg.correlatedGroups ?? []), { type: newGroupType, columns: cols }],
    });
    setGrpFirst(null);
    setGrpLast(null);
    setGrpEmail(null);
    setGrpStreet(null);
    setGrpCity(null);
    setGrpState(null);
    setGrpZip(null);
    setShowAddGroupForm(false);
  }

  function handleAddScenario() {
    if (!scenName.trim() || !scenCol) return;
    const next = [
      ...(tableCfg.scenarios ?? []),
      {
        name: scenName.trim(),
        count: Math.max(1, scenCount),
        columnOverrides: { [scenCol]: { type: 'CONSTANT' as GeneratorType, constantValue: scenVal } },
      },
    ];
    updateTableConfig({ scenarios: next });
    setScenName('');
    setScenCol(null);
    setScenVal('');
  }

  function handleAddRollup() {
    if (!newRollupTarget || !newRollupChild) return;
    if (newRollupFn !== 'COUNT' && !newRollupChildCol) return;
    const next: RollupRuleConfig[] = [
      ...(tableCfg.rollups ?? []),
      {
        targetColumn: newRollupTarget,
        childTable: newRollupChild,
        childColumn: newRollupFn === 'COUNT' ? undefined : newRollupChildCol ?? undefined,
        function: newRollupFn,
        where: newRollupWhere.trim() || undefined,
        orderByColumn: newRollupOrderBy || undefined,
      },
    ];
    updateTableConfig({ rollups: next });
    setNewRollupTarget(null);
    setNewRollupChildCol(null);
    setNewRollupWhere('');
    setNewRollupOrderBy(null);
  }

  function renderInspectorBody(col: ColumnDef, rule: ColumnRuleConfig, inDrawer: boolean) {
    const colLower = col.name.toLowerCase();
    const matchingRowChecks = (tableCfg.rowInvariants ?? [])
      .map((ri, idx) => ({ ri, idx }))
      .filter(({ ri }) => ri.expression?.toLowerCase().includes(colLower));
    const linkedBadges: { label: string; color: string }[] = [];
    if ((tableCfg.siblingSplits ?? []).some((s) => s.column.toLowerCase() === colLower)) {
      linkedBadges.push({ label: 'Exact Total Split', color: 'gray' });
    }
    if (
      (tableCfg.nonOverlappingRanges ?? []).some(
        (n) => n.startColumn.toLowerCase() === colLower || n.endColumn.toLowerCase() === colLower
      )
    ) {
      linkedBadges.push({ label: 'No Double-Booking', color: 'orange' });
    }
    if ((tableCfg.exclusiveGroups ?? []).some((g) => g.columns.some((c) => c.toLowerCase() === colLower))) {
      linkedBadges.push({ label: 'Either / Or', color: 'orange' });
    }
    if ((tableCfg.logicalUniqueKeys ?? []).some((u) => u.columns.some((c) => c.toLowerCase() === colLower))) {
      linkedBadges.push({ label: 'No Duplicates', color: 'gray' });
    }
    if ((tableCfg.linkedColumns ?? []).some((l) => l.columns.some((c) => c.toLowerCase() === colLower))) {
      linkedBadges.push({ label: 'Linked Stats', color: 'indigo' });
    }
    if ((tableCfg.nullGroups ?? []).some((g) => g.columns.some((c) => c.toLowerCase() === colLower))) {
      linkedBadges.push({ label: 'Blank Together', color: 'gray' });
    }
    if ((tableCfg.timeSeriesDrifts ?? []).some((d) => d.column.toLowerCase() === colLower)) {
      linkedBadges.push({ label: 'Time-Series Drift', color: 'gray' });
    }
    if ((tableCfg.categoricalDependencies ?? []).some((d) => d.targetColumn.toLowerCase() === colLower)) {
      linkedBadges.push({ label: 'Conditional Category', color: 'gray' });
    }
    const generatedCols = table.columns.filter((c) => !c.systemManaged).map((c) => c.name);
    const hasDbManagedCols = table.columns.some((c) => c.systemManaged);

    return (
      <Stack gap="md">
        {/* Live Column Sample Values strip — updates automatically as rules change */}
        <Stack
          gap={6}
          p="xs"
          style={{
            background: 'var(--sdg-surface-subtle)',
            border: '1px solid var(--sdg-border)',
            borderRadius: 8,
          }}
        >
          <Group justify="space-between" gap="xs">
            <Group gap={6}>
              <Sparkles size={13} color="var(--mantine-color-indigo-6)" />
              <Text size="11px" fw={600} tt="uppercase" c="dimmed" style={{ letterSpacing: '0.03em' }}>
                Live Sample Values
              </Text>
              {previewLoading && <Loader size={11} />}
            </Group>
            <Tooltip label="Regenerate sample preview" withArrow>
              <ActionIcon
                size="xs"
                variant="subtle"
                color="gray"
                aria-label="Refresh sample values"
                onClick={() => void handlePreview()}
              >
                <RefreshCw size={12} />
              </ActionIcon>
            </Tooltip>
          </Group>
          <Group gap={6} wrap="wrap">
            {(preview?.rows ?? []).slice(0, 5).map((r, idx) => {
              const val = r[col.name];
              return (
                <Badge
                  key={idx}
                  size="xs"
                  variant="default"
                  color="gray"
                  ff="monospace"
                  maw={180}
                  style={{ fontWeight: 500, textTransform: 'none' }}
                >
                  {val == null ? 'NULL' : String(val)}
                </Badge>
              );
            })}
            {!preview && !previewLoading && (
              <Text size="11px" c="dimmed">
                Generating live preview...
              </Text>
            )}
          </Group>
        </Stack>

        <ValidationIssuesBanner
          compact
          canEdit={canEdit}
          onApplyFix={onApplyFix}
          issues={validationIssues.filter(
            (i) =>
              i.column != null &&
              i.column.toLowerCase() === colLower &&
              (i.table == null ||
                i.table.toLowerCase() === tableKey.toLowerCase() ||
                i.table.toLowerCase() === formatSqlTableName(table.id).toLowerCase())
          )}
        />

        {templateNames.length > 0 && (
          <Select
            size={inDrawer ? 'sm' : 'xs'}
            label="Reusable Rule Template (optional)"
            clearable
            placeholder="None (configure directly below)"
            data={templateNames}
            value={rule.template ?? null}
            onChange={(v) => updateColumnRule(col.name, { template: v ?? undefined })}
          />
        )}

        <Select
          size={inDrawer ? 'sm' : 'xs'}
          label="Value Generator"
          data={GENERATOR_OPTIONS}
          value={rule.type ?? 'AUTO'}
          onChange={(v) => {
            const nextType = (v as GeneratorType) ?? 'AUTO';
            if (nextType === 'WEIGHTED_MIX' && (!rule.variants || rule.variants.length === 0)) {
              const isDate = col.logicalType === 'DATE' || col.logicalType === 'TIMESTAMP';
              updateColumnRule(col.name, {
                type: nextType,
                variants: [
                  {
                    label: 'Normal',
                    weight: 80,
                    rule: isDate
                      ? { type: 'RANGE', startDate: 'TODAY-90d', endDate: 'TODAY' }
                      : { type: 'RANGE', min: 10, max: 500 },
                  },
                  {
                    label: 'Outlier',
                    weight: 20,
                    rule: isDate
                      ? { type: 'RANGE', startDate: 'TODAY-2y', endDate: 'TODAY-91d' }
                      : { type: 'RANGE', min: 5000, max: 50000 },
                  },
                ],
              });
            } else {
              updateColumnRule(col.name, { type: nextType });
            }
          }}
        />

        <Divider label="Generator Settings" labelPosition="left" />
        {renderDrawerRuleControls(col, rule)}

        {col.nullable && (
          <>
            <Divider label="Null Rate" labelPosition="left" />
            <Stack gap={4}>
              <Group justify="space-between">
                <Text size="xs" c="dimmed">
                  Percentage of generated rows set to NULL
                </Text>
                <Badge size="sm" variant="light">
                  {Math.round((rule.nullRate ?? 0) * 100)}%
                </Badge>
              </Group>
              <Slider
                min={0}
                max={95}
                step={5}
                value={Math.round((rule.nullRate ?? 0) * 100)}
                onChange={(v) => updateColumnRule(col.name, { nullRate: v / 100 })}
              />
            </Stack>
          </>
        )}

        {/* Non-conflicting Column Checks & Linked Business Rules (synced with Business Rules & Quality Report) */}
        <Divider label={`Extra Checks & Business Rules on ${col.name}`} labelPosition="left" />
        <Stack gap="xs">
          {linkedBadges.length > 0 && (
            <Group gap={6} wrap="wrap">
              <Text size="xs" c="dimmed">
                Also governed by:
              </Text>
              {linkedBadges.map((b, bi) => (
                <Badge key={bi} size="xs" color={b.color} variant="light">
                  {b.label}
                </Badge>
              ))}
            </Group>
          )}

          {matchingRowChecks.map(({ ri, idx }) => (
            <Group
              key={idx}
              justify="space-between"
              px="xs"
              py={6}
              style={{ border: '1px solid var(--mantine-color-default-border)', borderRadius: 6 }}
            >
              <div>
                <Text size="xs" fw={600}>
                  {ri.name || `Check #${idx + 1}`}
                </Text>
                <Text size="11px" c="dimmed" ff="monospace">
                  {formatSpelToPlainEnglish(ri.expression)}
                </Text>
              </div>
              {canEdit && (
                <ActionIcon
                  className="sdg-danger-hover"
                  size="xs"
                  variant="subtle"
                  color="gray"
                  aria-label="Remove check"
                  onClick={() =>
                    updateTableConfig({
                      rowInvariants: (tableCfg.rowInvariants ?? []).filter((_, i) => i !== idx),
                    })
                  }
                >
                  <Trash2 size={12} />
                </ActionIcon>
              )}
            </Group>
          ))}

          {canEdit && (
            <Card withBorder p="xs" radius="sm">
              <Stack gap="xs">
                <Text size="xs" fw={600} c="dimmed">
                  + Add Check on {col.name} (synced with Business Rules &amp; Quality Report)
                </Text>
                <TextInput
                  size="xs"
                  label="Check Name (optional)"
                  placeholder={`e.g. ${col.name} valid range`}
                  value={colCheckName}
                  onChange={(e) => setColCheckName(e.currentTarget.value)}
                />
                <VisualConditionBuilder
                  variable="row"
                  columns={generatedCols}
                  compareColumns={generatedCols}
                  lockedColumn={col.name}
                  value={colCheckExpr}
                  onChange={setColCheckExpr}
                  label={`${col.name} must be...`}
                  placeholderValue="e.g. 0 or 20200101"
                />
                {hasDbManagedCols && (
                  <Text size="11px" c="dimmed">
                    Tip: DB-managed columns (like <code>SYS_START</code>) are populated by the database at insert time, so
                    use <code>End Date = TODAY-1d</code> instead of comparing against them here.
                  </Text>
                )}
                <Group justify="flex-end">
                  <Button
                    size="xs"
                    variant="light"
                    color="gray"
                    leftSection={<Plus size={12} />}
                    disabled={!colCheckExpr.trim()}
                    onClick={() => {
                      const name = colCheckName.trim() || `${col.name} check`;
                      const expr = colCheckExpr.trim();
                      const nextTables = { ...config.tables };
                      delete nextTables[formatSqlTableName(table.id)];
                      delete nextTables[table.id.name];
                      nextTables[tableKey] = {
                        ...tableCfg,
                        rowInvariants: [...(tableCfg.rowInvariants ?? []), { name, expression: expr }],
                      };
                      onConfigChange({
                        ...config,
                        tables: nextTables,
                        invariants: [
                          ...(config.invariants ?? []),
                          { name: `Verify: ${name}`, type: 'ROW_PREDICATE', table: tableKey, expression: expr },
                        ],
                      });
                      setColCheckName('');
                      setColCheckExpr('');
                    }}
                  >
                    Add Check
                  </Button>
                </Group>
              </Stack>
            </Card>
          )}
        </Stack>

        <Divider mt="xs" />
        <Group justify="space-between">
          <Button
            size="xs"
            variant="subtle"
            color="gray"
            onClick={() => {
              resetColumnRule(col.name);
              if (inDrawer) setEditingColName(null);
            }}
          >
            Reset to Auto
          </Button>
          <Button size="xs" onClick={() => setEditingColName(null)}>
            Done
          </Button>
        </Group>
      </Stack>
    );
  }

  return (
    <Stack gap="md">
      {/* Top Table Settings Card */}
      <Card withBorder padding="md">
        <Stack gap="sm">
          <Group justify="space-between" wrap="wrap">
            <Group gap="xs">
              {table.id.dataSource && (
                <Badge color="indigo" variant="filled">
                  {table.id.dataSource}
                </Badge>
              )}
              <Text fw={700} size="lg">
                {table.id.name}
              </Text>
              {table.id.schema && (
                <Text size="sm" c="dimmed">
                  ({table.id.schema})
                </Text>
              )}
              <Badge variant="outline" color="gray">
                {table.columns.length} cols
              </Badge>
              {isDirty && (
                <Badge color="orange" variant="light">
                  Unsaved changes
                </Badge>
              )}
            </Group>

            <Group gap="xs">
              <Button size="xs" variant="light" leftSection={<Eye size={14} />} loading={previewLoading} onClick={handlePreview}>
                Preview Sample Rows
              </Button>
              {canEdit && (
                <>
                  <Button
                    size="xs"
                    variant="default"
                    leftSection={<RotateCcw size={14} />}
                    disabled={!isDirty}
                    onClick={() => {
                      onRevertConfig();
                      setPreview(null);
                    }}
                  >
                    Revert
                  </Button>
                  <Button size="xs" leftSection={<Save size={14} />} loading={saving} disabled={!isDirty} onClick={handleSave}>
                    Save Table Rules
                  </Button>
                </>
              )}
            </Group>
          </Group>

          <Divider />

          {/* Active Business Rules & Lifecycles summary strip (immediately visible above columns) */}
          {((tableCfg.lifecycleChain?.steps?.length ?? 0) > 0 ||
            (tableCfg.stateMachine?.states?.length ?? 0) > 0 ||
            (tableCfg.parentCardinalityRules?.length ?? 0) > 0 ||
            (tableCfg.siblingSplits?.length ?? 0) > 0 ||
            (tableCfg.scopedForeignKeys?.length ?? 0) > 0 ||
            (tableCfg.nonOverlappingRanges?.length ?? 0) > 0 ||
            (tableCfg.exclusiveGroups?.length ?? 0) > 0 ||
            (tableCfg.logicalUniqueKeys?.length ?? 0) > 0 ||
            (tableCfg.rowInvariants?.length ?? 0) > 0 ||
            (tableCfg.linkedColumns?.length ?? 0) > 0 ||
            (tableCfg.nullGroups?.length ?? 0) > 0 ||
            (tableCfg.timeSeriesDrifts?.length ?? 0) > 0 ||
            (tableCfg.categoricalDependencies?.length ?? 0) > 0 ||
            tableCfg.selfRefHierarchy != null) && (
            <Group
              justify="space-between"
              px="sm"
              py={6}
              style={{
                borderRadius: 8,
                background: 'var(--mantine-color-indigo-light)',
                border: '1px solid var(--mantine-color-indigo-light-hover)',
              }}
            >
              <Group gap="xs" wrap="wrap">
                <Group gap={5}>
                  <ShieldCheck size={14} color="var(--mantine-color-indigo-6)" />
                  <Text size="xs" fw={700} c="indigo">
                    Active Business Rules:
                  </Text>
                </Group>
                {(tableCfg.lifecycleChain?.steps?.length ?? 0) > 0 && (
                  <Badge size="xs" color="gray" variant="default">
                    Step History ({tableCfg.lifecycleChain!.steps.length})
                  </Badge>
                )}
                {(tableCfg.stateMachine?.states?.length ?? 0) > 0 && (
                  <Badge size="xs" color="gray" variant="default">
                    Branching Flow ({tableCfg.stateMachine!.states.length})
                  </Badge>
                )}
                {(tableCfg.parentCardinalityRules?.length ?? 0) > 0 && (
                  <Badge size="xs" color="gray" variant="default">
                    Child Count ({tableCfg.parentCardinalityRules!.length})
                  </Badge>
                )}
                {(tableCfg.siblingSplits?.length ?? 0) > 0 && (
                  <Badge size="xs" color="gray" variant="default">
                    Exact Total ({tableCfg.siblingSplits!.length})
                  </Badge>
                )}
                {(tableCfg.scopedForeignKeys?.length ?? 0) > 0 && (
                  <Badge size="xs" color="gray" variant="default">
                    Same Owner ({tableCfg.scopedForeignKeys!.length})
                  </Badge>
                )}
                {(tableCfg.nonOverlappingRanges?.length ?? 0) > 0 && (
                  <Badge size="xs" color="gray" variant="default">
                    No Overlap ({tableCfg.nonOverlappingRanges!.length})
                  </Badge>
                )}
                {(tableCfg.linkedColumns?.length ?? 0) > 0 && (
                  <Badge size="xs" color="gray" variant="default">
                    Linked Stats ({tableCfg.linkedColumns!.length})
                  </Badge>
                )}
                {(tableCfg.nullGroups?.length ?? 0) > 0 && (
                  <Badge size="xs" color="gray" variant="default">
                    Blank Together ({tableCfg.nullGroups!.length})
                  </Badge>
                )}
                {(tableCfg.timeSeriesDrifts?.length ?? 0) > 0 && (
                  <Badge size="xs" color="gray" variant="default">
                    Time Drift ({tableCfg.timeSeriesDrifts!.length})
                  </Badge>
                )}
                {(tableCfg.categoricalDependencies?.length ?? 0) > 0 && (
                  <Badge size="xs" color="gray" variant="default">
                    Category Link ({tableCfg.categoricalDependencies!.length})
                  </Badge>
                )}
                {(tableCfg.exclusiveGroups?.length ?? 0) > 0 && (
                  <Badge size="xs" color="gray" variant="default">
                    Either / Or ({tableCfg.exclusiveGroups!.length})
                  </Badge>
                )}
                {(tableCfg.logicalUniqueKeys?.length ?? 0) > 0 && (
                  <Badge size="xs" color="gray" variant="default">
                    No Duplicates ({tableCfg.logicalUniqueKeys!.length})
                  </Badge>
                )}
                {(tableCfg.rowInvariants?.length ?? 0) > 0 && (
                  <Badge size="xs" color="gray" variant="default">
                    Row Check ({tableCfg.rowInvariants!.length})
                  </Badge>
                )}
                {tableCfg.selfRefHierarchy != null && (
                  <Badge size="xs" color="gray" variant="default">
                    Tree Depth ≤ {tableCfg.selfRefHierarchy.maxDepth ?? 5}
                  </Badge>
                )}
              </Group>
              <Button
                size="compact-xs"
                variant="white"
                color="indigo"
                onClick={() => setAdvancedTab(advancedTab === 'invariants' ? 'columns' : 'invariants')}
              >
                {advancedTab === 'invariants' ? 'View Columns' : 'Open Business Rules Tab'}
              </Button>
            </Group>
          )}

          <fieldset disabled={!canEdit} style={{ border: 0, padding: 0, margin: 0, minWidth: 0 }}>
          <Group align="flex-end" wrap="wrap" gap="md">
            <Select
              size="xs"
              label="How should SDG populate this table?"
              w={300}
              data={POPULATE_OPTIONS}
              value={tableCfg.mode ?? 'GENERATE'}
              onChange={(v) => updateTableConfig({ mode: (v as TableMode) ?? 'GENERATE' })}
            />

            {(tableCfg.mode ?? 'GENERATE') === 'GENERATE' && (
              <>
                {(tableCfg.lifecycleChain?.steps?.length ?? 0) > 0 ? (
                  <Alert variant="light" color="teal" py={6} px="sm" style={{ flex: 1, minWidth: 260 }}>
                    <Text size="xs">
                      Row count driven by <strong>Ordered Lifecycle Chain</strong> ({tableCfg.lifecycleChain!.steps.length} steps per parent in{' '}
                      <code>{tableCfg.lifecycleChain!.parentTable || tableCfg.parentTable || parentOptions[0]}</code>).
                    </Text>
                  </Alert>
                ) : (tableCfg.stateMachine?.states?.length ?? 0) > 0 ? (
                  <Alert variant="light" color="gray" py={6} px="sm" style={{ flex: 1, minWidth: 260 }}>
                    <Text size="xs">
                      Row count driven by <strong>Branching State Machine</strong> ({tableCfg.stateMachine!.states.length} states starting at{' '}
                      <code>{tableCfg.stateMachine!.initialState}</code> per parent in{' '}
                      <code>{tableCfg.stateMachine!.parentTable || tableCfg.parentTable || parentOptions[0]}</code>).
                    </Text>
                  </Alert>
                ) : (tableCfg.parentCardinalityRules?.length ?? 0) > 0 ? (
                  <Alert variant="light" color="indigo" py={6} px="sm" style={{ flex: 1, minWidth: 260 }}>
                    <Text size="xs">
                      Row count driven by <strong>Conditional Cardinality</strong> ({tableCfg.parentCardinalityRules!.length} rules on{' '}
                      <code>{tableCfg.parentTable || parentOptions[0]}</code>).
                    </Text>
                  </Alert>
                ) : (
                  <>
                    {parentOptions.length > 0 && (
                      <div>
                        <Text size="xs" fw={500} mb={4}>
                          Row count strategy
                        </Text>
                        <SegmentedControl
                          size="xs"
                          value={rowStrategy}
                          onChange={(v) => switchRowStrategy(v as 'fixed' | 'perParent')}
                          data={[
                            { value: 'fixed', label: 'Fixed row count' },
                            { value: 'perParent', label: 'Per parent record' },
                          ]}
                        />
                      </div>
                    )}

                    {rowStrategy === 'fixed' ? (
                      <NumberInput
                        size="xs"
                        label="Rows to generate"
                        w={150}
                        min={0}
                        value={tableCfg.rows ?? config.defaultRows}
                        onChange={(v) => updateTableConfig({ rows: Number(v) || 0 })}
                      />
                    ) : (
                      <Group gap={8} align="center" pb={2}>
                        <Text size="xs" fw={500}>
                          Generate
                        </Text>
                        <NumberInput
                          size="xs"
                          w={66}
                          min={0}
                          value={tableCfg.minPerParent ?? 1}
                          onChange={(v) => updateTableConfig({ minPerParent: Number(v) || 0 })}
                        />
                        <Text size="xs">to</Text>
                        <NumberInput
                          size="xs"
                          w={66}
                          min={1}
                          value={tableCfg.maxPerParent ?? 3}
                          onChange={(v) => updateTableConfig({ maxPerParent: Number(v) || 1 })}
                        />
                        <Text size="xs">rows per row in</Text>
                        <Select
                          size="xs"
                          w={210}
                          data={parentOptions}
                          value={tableCfg.parentTable ?? parentOptions[0] ?? null}
                          onChange={(v) => updateTableConfig({ parentTable: v ?? undefined })}
                        />
                        <Select
                          size="xs"
                          w={150}
                          aria-label="Count curve"
                          data={[
                            { value: 'UNIFORM', label: 'Flat count' },
                            { value: 'POISSON', label: 'Poisson count' },
                            { value: 'NEGATIVE_BINOMIAL', label: 'Spiky (Neg. Bin.)' },
                          ]}
                          value={tableCfg.cardinalityDistribution ?? 'UNIFORM'}
                          onChange={(v) =>
                            updateTableConfig({
                              cardinalityDistribution:
                                !v || v === 'UNIFORM' ? undefined : (v as TableConfig['cardinalityDistribution']),
                              cardinalityMean: !v || v === 'UNIFORM' ? undefined : tableCfg.cardinalityMean,
                              cardinalityDispersion: v === 'NEGATIVE_BINOMIAL' ? tableCfg.cardinalityDispersion : undefined,
                            })
                          }
                        />
                        <RuleExamplePopover ruleId="count-curve" />
                        {tableCfg.cardinalityDistribution && tableCfg.cardinalityDistribution !== 'UNIFORM' && (
                          <NumberInput
                            size="xs"
                            w={84}
                            min={0.1}
                            step={0.5}
                            aria-label="Average rows per parent"
                            placeholder="avg"
                            value={tableCfg.cardinalityMean ?? ''}
                            onChange={(v) => updateTableConfig({ cardinalityMean: v === '' ? undefined : Number(v) })}
                          />
                        )}
                        {tableCfg.cardinalityDistribution === 'NEGATIVE_BINOMIAL' && (
                          <NumberInput
                            size="xs"
                            w={74}
                            min={0.1}
                            step={0.25}
                            aria-label="Dispersion r"
                            placeholder="r=1"
                            value={tableCfg.cardinalityDispersion ?? ''}
                            onChange={(v) => updateTableConfig({ cardinalityDispersion: v === '' ? undefined : Number(v) })}
                          />
                        )}
                      </Group>
                    )}
                  </>
                )}
                {parentOptions.length > 0 && (
                  <div>
                    <Group gap={6} mb={4}>
                      <Text size="xs" fw={500}>
                        Parent distribution
                      </Text>
                      <RuleExamplePopover ruleId="parent-skew" />
                    </Group>
                    <SegmentedControl
                      size="xs"
                      value={tableCfg.fkDistribution ?? 'UNIFORM'}
                      onChange={(v) => updateTableConfig({ fkDistribution: (v as 'UNIFORM' | 'ZIPF') ?? 'UNIFORM' })}
                      data={[
                        { value: 'UNIFORM', label: 'Uniform' },
                        { value: 'ZIPF', label: '80/20 Skew (Zipf)' },
                      ]}
                    />
                  </div>
                )}
              </>
            )}

            {tableCfg.mode === 'SEED_FILE' && (
              <Group gap="xs" align="flex-end">
                <TextInput
                  size="xs"
                  label="Project CSV file name"
                  w={200}
                  placeholder="categories.csv"
                  value={tableCfg.seedFile ?? ''}
                  onChange={(e) => updateTableConfig({ seedFile: e.currentTarget.value })}
                />
                <FileButton
                  accept=".csv,text/csv"
                  onChange={async (file) => {
                    if (!file) return;
                    try {
                      const res = await api.uploadSeedFile(workspace, file);
                      updateTableConfig({ seedFile: res.seedFile });
                      notifications.show({ title: 'Seed CSV uploaded', message: res.seedFile, color: 'teal' });
                    } catch (e) {
                      notifications.show({ title: 'Upload failed', message: String(e), color: 'red' });
                    }
                  }}
                >
                  {(props) => (
                    <Button {...props} size="xs" variant="light" leftSection={<Upload size={13} />}>
                      Upload CSV
                    </Button>
                  )}
                </FileButton>
              </Group>
            )}
          </Group>
          </fieldset>
        </Stack>
      </Card>

      {tableCfg.mode === 'SKIP' && (
        <Alert color="gray" title="This table will be skipped">
          SDG will not generate or insert rows here (useful for trigger-populated audit tables).
        </Alert>
      )}

      {/* Single-Row Top-Level Table Workspace Tabs + Live Split-Pane Studio */}
      <Card withBorder padding="md" id="sdg-business-rules-section">
        <Tabs value={advancedTab} onChange={(v) => setAdvancedTab(v ?? 'columns')}>
          <Tabs.List mb="md" className="sdg-tabs-strip">
            <Tabs.Tab value="columns" leftSection={<Table2 size={14} />}>
              Columns ({table.columns.length})
            </Tabs.Tab>
            <Tabs.Tab value="invariants" leftSection={<ShieldCheck size={14} />}>
              Rules (
              {(tableCfg.parentCardinalityRules ?? []).length +
                (tableCfg.lifecycleChain?.steps?.length ? 1 : 0) +
                (tableCfg.stateMachine?.states?.length ? 1 : 0) +
                (tableCfg.siblingSplits ?? []).length +
                (tableCfg.scopedForeignKeys ?? []).length +
                (tableCfg.nonOverlappingRanges ?? []).length +
                (tableCfg.exclusiveGroups ?? []).length +
                (tableCfg.logicalUniqueKeys ?? []).length +
                (tableCfg.rowInvariants ?? []).length +
                (tableCfg.linkedColumns ?? []).length +
                (tableCfg.nullGroups ?? []).length +
                (tableCfg.timeSeriesDrifts ?? []).length +
                (tableCfg.categoricalDependencies ?? []).length +
                (tableCfg.selfRefHierarchy != null ? 1 : 0)}
              )
            </Tabs.Tab>
            <Tabs.Tab value="groups" leftSection={<Users size={14} />}>
              Presets ({(tableCfg.correlatedGroups ?? []).length})
            </Tabs.Tab>
            <Tabs.Tab value="lookups" leftSection={<FileSpreadsheet size={14} />}>
              Lookups ({(tableCfg.lookupGroups ?? []).length})
            </Tabs.Tab>
            <Tabs.Tab value="scd2" leftSection={<History size={14} />}>
              SCD Type 2{tableCfg.scd2 ? ' · On' : ''}
            </Tabs.Tab>
            <Tabs.Tab value="rollups" leftSection={<Calculator size={14} />}>
              Rollups ({(tableCfg.rollups ?? []).length})
            </Tabs.Tab>
            <Tabs.Tab value="scenarios" leftSection={<FlaskConical size={14} />}>
              Scenarios ({(tableCfg.scenarios ?? []).length})
            </Tabs.Tab>
          </Tabs.List>

          <Tabs.Panel value="columns">
            <div className="sdg-studio-container" ref={studioContainerRef}>
              <div className={`sdg-studio-split${editingCol && isWideStudio ? ' sdg-studio-split--open' : ''}`}>
                <Stack gap="sm" style={{ minWidth: 0 }}>
                  <Group justify="space-between" wrap="wrap" gap="xs">
                    <Group gap="xs" wrap="wrap">
                      <TextInput
                        size="xs"
                        w={240}
                        placeholder="Filter columns by name or type..."
                        leftSection={<Search size={13} />}
                        value={colSearch}
                        onChange={(e) => setColSearch(e.currentTarget.value)}
                      />
                      {canEdit && (
                        <Group gap={4} visibleFrom="lg">
                          <Kbd size="xs">↑</Kbd>
                          <Kbd size="xs">↓</Kbd>
                          <Text size="11px" c="dimmed">
                            navigate ·
                          </Text>
                          <Kbd size="xs">↵</Kbd>
                          <Text size="11px" c="dimmed">
                            inspect
                          </Text>
                        </Group>
                      )}
                    </Group>
                    <SegmentedControl
                      size="xs"
                      value={colFilter}
                      onChange={(v) => setColFilter(v as ColFilter)}
                      data={[
                        { label: `All (${table.columns.length})`, value: 'all' },
                        { label: 'Custom Rules', value: 'custom' },
                        { label: 'PK / FK', value: 'keys' },
                        { label: 'CHECK / ENUM', value: 'constrained' },
                      ]}
                    />
                  </Group>

                  <ScrollArea>
                    <Table highlightOnHover fz="xs" verticalSpacing="sm">
                      <Table.Thead>
                        <Table.Tr>
                          <Table.Th>Column</Table.Th>
                          <Table.Th>Type &amp; Constraints</Table.Th>
                          <Table.Th>Generation Rule</Table.Th>
                          {preview && !editingCol && <Table.Th>Sample Value</Table.Th>}
                          <Table.Th w={96} ta="right">
                            Action
                          </Table.Th>
                        </Table.Tr>
                      </Table.Thead>
                      <Table.Tbody>
                        {filteredColumns.map((col) => {
                          const rule = tableCfg.columns?.[col.name] ?? {};
                          const isPk = pkColSet.has(col.name.toUpperCase());
                          const isFk = fkColSet.has(col.name.toUpperCase());
                          const locked = col.systemManaged || isFk;
                          const summary = summarizeRule(col, rule);
                          const sampleVal = preview?.rows?.[0]?.[col.name];
                          const isActiveRow = editingColName === col.name || focusedColName === col.name;

                          return (
                            <Table.Tr
                              key={col.name}
                              className={isActiveRow ? 'sdg-col-row-active' : undefined}
                              style={{ cursor: locked || !canEdit ? 'default' : 'pointer' }}
                              onClick={() => {
                                if (!locked && canEdit) {
                                  setEditingColName(col.name);
                                  setFocusedColName(col.name);
                                }
                              }}
                            >
                              <Table.Td>
                                <Group gap={6} wrap="nowrap">
                                  {isPk ? (
                                    <KeyRound size={13} color="var(--mantine-color-orange-6)" />
                                  ) : isFk ? (
                                    <Link2 size={13} color="var(--mantine-color-indigo-5)" />
                                  ) : null}
                                  <Text size="xs" fw={600}>
                                    {col.name}
                                  </Text>
                                </Group>
                              </Table.Td>
                              <Table.Td>
                                <Group gap={5} wrap="wrap">
                                  <Text size="xs" ff="monospace" c="dimmed">
                                    {formatSqlType(col)}
                                  </Text>
                                  {!col.nullable && (
                                    <Badge size="xs" variant="outline" color="gray">
                                      NOT NULL
                                    </Badge>
                                  )}
                                  {col.identity && (
                                    <Badge size="xs" variant="light" color="gray">
                                      IDENTITY
                                    </Badge>
                                  )}
                                  {(rule.nullRate ?? 0) > 0 && (
                                    <Badge size="xs" variant="light" color="orange">
                                      {Math.round((rule.nullRate ?? 0) * 100)}% null
                                    </Badge>
                                  )}
                                </Group>
                              </Table.Td>
                              <Table.Td>
                                <Group gap={6} wrap="nowrap">
                                  <Badge
                                    size="xs"
                                    color={summary.color}
                                    variant={summary.color === 'indigo' ? 'light' : 'default'}
                                    style={{ flexShrink: 0 }}
                                  >
                                    {summary.badge}
                                  </Badge>
                                  <Text size="xs" c="dimmed" ff="monospace" truncate maw={editingCol && isWideStudio ? 170 : 320} title={summary.detail}>
                                    {summary.detail}
                                  </Text>
                                </Group>
                              </Table.Td>
                              {preview && !editingCol && (
                                <Table.Td ff="monospace">
                                  <Text size="xs" truncate maw={170}>
                                    {sampleVal == null ? (
                                      <Text span c="dimmed" fs="italic">
                                        NULL
                                      </Text>
                                    ) : (
                                      String(sampleVal)
                                    )}
                                  </Text>
                                </Table.Td>
                              )}
                              <Table.Td ta="right">
                                {locked ? (
                                  <Tooltip label={isFk ? 'Managed automatically by Foreign Key relationship' : 'System-managed column'}>
                                    <Badge size="xs" color="gray" variant="light" leftSection={<Lock size={10} />}>
                                      Managed
                                    </Badge>
                                  </Tooltip>
                                ) : canEdit ? (
                                  <Button
                                    size="compact-xs"
                                    variant={editingColName === col.name ? 'light' : 'subtle'}
                                    color="indigo"
                                    leftSection={<SlidersHorizontal size={12} />}
                                    onClick={(e) => {
                                      e.stopPropagation();
                                      setEditingColName(col.name);
                                      setFocusedColName(col.name);
                                    }}
                                  >
                                    {editingColName === col.name ? 'Editing' : 'Edit'}
                                  </Button>
                                ) : (
                                  <Badge size="xs" color="gray" variant="outline" leftSection={<Lock size={10} />}>
                                    Read-only
                                  </Badge>
                                )}
                              </Table.Td>
                            </Table.Tr>
                          );
                        })}
                      </Table.Tbody>
                    </Table>
                  </ScrollArea>
                </Stack>

                {/* Docked Live Column Inspector (container >= 820px — zero darkened backdrop!) */}
                {editingCol && isWideStudio && (
                  <aside className="sdg-studio-inspector" aria-label={`Column inspector for ${editingCol.name}`}>
                    <Group
                      justify="space-between"
                      px="md"
                      py="sm"
                      style={{
                        borderBottom: '1px solid var(--sdg-border)',
                        position: 'sticky',
                        top: 0,
                        background: 'var(--sdg-surface-bg)',
                        zIndex: 4,
                      }}
                    >
                      <Group gap="xs" wrap="nowrap" style={{ minWidth: 0 }}>
                        <SlidersHorizontal size={15} color="var(--mantine-color-indigo-6)" style={{ flexShrink: 0 }} />
                        <Text fw={700} size="sm" truncate>
                          {editingCol.name}
                        </Text>
                        <Badge size="xs" variant="light" color="gray" ff="monospace" style={{ flexShrink: 0 }}>
                          {formatSqlType(editingCol)}
                        </Badge>
                      </Group>
                      <ActionIcon
                        size="sm"
                        variant="subtle"
                        color="gray"
                        aria-label="Close inspector"
                        onClick={() => {
                          setEditingColName(null);
                          setColCheckExpr('');
                          setColCheckName('');
                        }}
                      >
                        <X size={15} />
                      </ActionIcon>
                    </Group>
                    <div style={{ padding: 16 }}>{renderInspectorBody(editingCol, editingRule, false)}</div>
                  </aside>
                )}
              </div>
            </div>
          </Tabs.Panel>

          <Tabs.Panel value="invariants">
            <BusinessRulesPanel
              workspace={workspace}
              projectConfig={config}
              table={table}
              allTables={allTables}
              tableConfig={tableCfg}
              canEdit={canEdit}
              focusSection={focusRuleSection}
              onUpdateTableConfig={updateTableConfig}
              onAddInvariant={(inv) =>
                onConfigChange({ ...config, invariants: [...(config.invariants ?? []), inv] })
              }
              onJumpToTable={onJumpToTable}
            />
          </Tabs.Panel>

          <Tabs.Panel value="groups">
            <Stack gap="sm">
              <Group justify="space-between" align="center" wrap="wrap" gap="xs">
                <Text size="xs" c="dimmed" style={{ flex: 1, minWidth: 240 }}>
                  Built-in smart tuple generators: matching person names + emails (<code>PERSON_EMAIL</code>) or state-accurate US cities &amp; ZIP codes (<code>US_ADDRESS</code>). Need your own custom domain columns?
                </Text>
                <Button
                  size="compact-xs"
                  variant="subtle"
                  color="gray"
                  leftSection={<FileSpreadsheet size={12} />}
                  onClick={() => setAdvancedTab('lookups')}
                >
                  Use Custom Lookup CSVs →
                </Button>
              </Group>

              {(tableCfg.correlatedGroups ?? []).map((g, idx) => (
                <Group
                  key={idx}
                  justify="space-between"
                  px="sm"
                  py={6}
                  style={{ border: '1px solid var(--sdg-border)', borderRadius: 8 }}
                >
                  <Group gap="xs">
                    <Badge size="xs" color="indigo" variant="light">
                      {g.type}
                    </Badge>
                    <Text size="xs" ff="monospace">
                      {Object.entries(g.columns ?? {})
                        .map(([k, v]) => `${k} → ${v}`)
                        .join(' · ')}
                    </Text>
                  </Group>
                  {canEdit && (
                    <ActionIcon className="sdg-danger-hover"
                      size="sm"
                      variant="subtle"
                      color="gray"
                      aria-label="Remove preset"
                      onClick={() =>
                        updateTableConfig({
                          correlatedGroups: (tableCfg.correlatedGroups ?? []).filter((_, i) => i !== idx),
                        })
                      }
                    >
                      <Trash2 size={14} />
                    </ActionIcon>
                  )}
                </Group>
              ))}

              {!canEdit ? (
                (tableCfg.correlatedGroups ?? []).length === 0 && (
                  <Text size="xs" c="dimmed" fs="italic">
                    No built-in presets configured on this table.
                  </Text>
                )
              ) : (tableCfg.correlatedGroups ?? []).length > 0 && !showAddGroupForm ? (
                <Group justify="flex-start">
                  <Tooltip
                    label="Add another preset if this table has multiple addresses (e.g. billing + shipping) or multiple contacts"
                    withArrow
                  >
                    <Button
                      size="xs"
                      variant="light"
                      leftSection={<Plus size={13} />}
                      onClick={() => setShowAddGroupForm(true)}
                    >
                      Add Another Built-in Preset
                    </Button>
                  </Tooltip>
                </Group>
              ) : (
                <Group
                  align="flex-end"
                  gap="xs"
                  wrap="wrap"
                  p={(tableCfg.correlatedGroups ?? []).length > 0 ? 'xs' : 0}
                  style={
                    (tableCfg.correlatedGroups ?? []).length > 0
                      ? { border: '1px dashed var(--sdg-border)', borderRadius: 8 }
                      : undefined
                  }
                >
                  <Select
                    size="xs"
                    label="Built-in Preset"
                    w={190}
                    data={[
                      { value: 'PERSON_EMAIL', label: 'Person + Email' },
                      { value: 'US_ADDRESS', label: 'US City / State / ZIP' },
                    ]}
                    value={newGroupType}
                    onChange={(v) => setNewGroupType((v as 'PERSON_EMAIL' | 'US_ADDRESS') ?? 'PERSON_EMAIL')}
                  />
                  {newGroupType === 'PERSON_EMAIL' ? (
                    <>
                      <Select size="xs" label="First Name" w={140} clearable data={allColNames} value={grpFirst} onChange={setGrpFirst} />
                      <Select size="xs" label="Last Name" w={140} clearable data={allColNames} value={grpLast} onChange={setGrpLast} />
                      <Select size="xs" label="Email" w={140} clearable data={allColNames} value={grpEmail} onChange={setGrpEmail} />
                    </>
                  ) : (
                    <>
                      <Select size="xs" label="Street (opt)" w={130} clearable data={allColNames} value={grpStreet} onChange={setGrpStreet} />
                      <Select size="xs" label="City" w={130} clearable data={allColNames} value={grpCity} onChange={setGrpCity} />
                      <Select size="xs" label="State" w={130} clearable data={allColNames} value={grpState} onChange={setGrpState} />
                      <Select size="xs" label="ZIP" w={130} clearable data={allColNames} value={grpZip} onChange={setGrpZip} />
                    </>
                  )}
                  <Button size="xs" variant="light" leftSection={<Plus size={13} />} onClick={handleAddCorrelatedGroup}>
                    Add Preset
                  </Button>
                  {(tableCfg.correlatedGroups ?? []).length > 0 && (
                    <Button size="xs" variant="subtle" color="gray" onClick={() => setShowAddGroupForm(false)}>
                      Cancel
                    </Button>
                  )}
                </Group>
              )}
            </Stack>
          </Tabs.Panel>

          <Tabs.Panel value="lookups">
            <Stack gap="sm">
              <Text size="xs" c="dimmed">
                Upload any reference CSV (e.g. <code>offices.csv</code>, <code>plans.csv</code>, or <code>gl_codes.csv</code>) to correlate your own columns. CSV headers <strong>do not</strong> need to match your DB column names — pick each DB column and the CSV header it should read from below.
              </Text>
              {(tableCfg.lookupGroups ?? []).map((lg, idx) => (
                <Group
                  key={idx}
                  justify="space-between"
                  px="sm"
                  py={6}
                  style={{ border: '1px solid var(--sdg-border)', borderRadius: 8 }}
                >
                  <Group gap="xs" wrap="wrap">
                    <Badge size="xs" color="gray" variant="filled">
                      {lg.csvFile}
                    </Badge>
                    <Text size="xs" ff="monospace">
                      {Object.entries(lg.columnMapping ?? {})
                        .map(([tcCol, csvHdr]) => `${tcCol} ← ${csvHdr}`)
                        .join(' · ')}
                    </Text>
                    {lg.weightColumn && (
                      <Badge size="xs" color="gray" variant="outline">
                        weight: {lg.weightColumn}
                      </Badge>
                    )}
                  </Group>
                  {canEdit && (
                    <ActionIcon className="sdg-danger-hover"
                      size="sm"
                      variant="subtle"
                      color="gray"
                      aria-label="Remove lookup CSV group"
                      onClick={() =>
                        updateTableConfig({
                          lookupGroups: (tableCfg.lookupGroups ?? []).filter((_, i) => i !== idx),
                        })
                      }
                    >
                      <Trash2 size={14} />
                    </ActionIcon>
                  )}
                </Group>
              ))}

              {!canEdit ? (
                (tableCfg.lookupGroups ?? []).length === 0 && (
                  <Text size="xs" c="dimmed" fs="italic">
                    No custom lookup CSVs configured on this table.
                  </Text>
                )
              ) : (
              <>
              <Group align="flex-end" gap="xs" wrap="wrap">
                <TextInput
                  size="xs"
                  label="Lookup CSV File"
                  placeholder="offices.csv"
                  w={180}
                  value={lookupFile}
                  onChange={(e) => setLookupFile(e.currentTarget.value)}
                />
                <FileButton
                  accept=".csv,text/csv"
                  onChange={async (file) => {
                    if (!file) return;
                    try {
                      const res = await api.uploadSeedFile(workspace, file);
                      setLookupFile(res.seedFile);
                      const cleanHeaders = Array.from(
                        new Set((res.headers ?? []).map((h) => h.trim()).filter(Boolean))
                      );
                      setLookupHeaders(cleanHeaders);
                      setLookupMapping({});
                      setLookupWeightCol(null);
                      setLookupMapTableCol(null);
                      setLookupMapCsvCol(null);
                      notifications.show({
                        title: 'Lookup CSV uploaded',
                        message: `${res.seedFile} (${cleanHeaders.length} CSV headers detected — map them to DB columns below)`,
                        color: 'teal',
                      });
                    } catch (e) {
                      notifications.show({ title: 'Upload failed', message: String(e), color: 'red' });
                    }
                  }}
                >
                  {(props) => (
                    <Button {...props} size="xs" variant="light" leftSection={<Upload size={13} />}>
                      Upload Lookup CSV
                    </Button>
                  )}
                </FileButton>
                {lookupHeaders.length > 0 && (
                  <Select
                    size="xs"
                    label="Weight Column (opt)"
                    w={160}
                    clearable
                    data={lookupHeaders}
                    value={lookupWeightCol}
                    onChange={setLookupWeightCol}
                  />
                )}
              </Group>

              {lookupFile && (
                <Stack gap={6} p="xs" style={{ border: '1px solid var(--sdg-border)', borderRadius: 8 }}>
                  <Group align="flex-end" gap="xs" wrap="wrap">
                    <Select
                      size="xs"
                      label="DB Table Column"
                      placeholder="Pick DB column"
                      w={170}
                      data={allColNames}
                      value={lookupMapTableCol}
                      onChange={setLookupMapTableCol}
                    />
                    {lookupHeaders.length > 0 ? (
                      <Select
                        size="xs"
                        label="CSV Header (from file)"
                        placeholder="Pick CSV header"
                        w={170}
                        data={lookupHeaders}
                        value={lookupMapCsvCol}
                        onChange={setLookupMapCsvCol}
                      />
                    ) : (
                      <TextInput
                        size="xs"
                        label="CSV Header (from file)"
                        w={170}
                        placeholder="e.g. OfficeCity"
                        value={lookupMapCsvCol ?? ''}
                        onChange={(e) => setLookupMapCsvCol(e.currentTarget.value)}
                      />
                    )}
                    <Button
                      size="xs"
                      variant="default"
                      disabled={!lookupMapTableCol || !lookupMapCsvCol}
                      onClick={() => {
                        if (!lookupMapTableCol || !lookupMapCsvCol) return;
                        setLookupMapping((prev) => ({ ...prev, [lookupMapTableCol]: lookupMapCsvCol }));
                        setLookupMapTableCol(null);
                        setLookupMapCsvCol(null);
                      }}
                    >
                      Map Column
                    </Button>
                    <Button
                      size="xs"
                      color="indigo"
                      leftSection={<Plus size={13} />}
                      disabled={Object.keys(lookupMapping).length === 0}
                      onClick={() => {
                        updateTableConfig({
                          lookupGroups: [
                            ...(tableCfg.lookupGroups ?? []),
                            {
                              csvFile: lookupFile.trim(),
                              columnMapping: lookupMapping,
                              weightColumn: lookupWeightCol || undefined,
                            },
                          ],
                        });
                        setLookupMapping({});
                        setLookupWeightCol(null);
                      }}
                    >
                      Save Lookup Group
                    </Button>
                  </Group>
                  {Object.keys(lookupMapping).length > 0 && (
                    <Group gap={6} wrap="wrap">
                      {Object.entries(lookupMapping).map(([k, v]) => (
                        <Badge
                          key={k}
                          size="xs"
                          color="gray"
                          variant="light"
                          rightSection={
                            <ActionIcon
                              size={12}
                              variant="transparent"
                              color="gray"
                              aria-label={`Remove ${k} mapping`}
                              onClick={() =>
                                setLookupMapping((prev) => {
                                  const next = { ...prev };
                                  delete next[k];
                                  return next;
                                })
                              }
                            >
                              <X size={10} />
                            </ActionIcon>
                          }
                        >
                          {k} ← {v}
                        </Badge>
                      ))}
                    </Group>
                  )}
                </Stack>
              )}
              </>
              )}
            </Stack>
          </Tabs.Panel>

          <Tabs.Panel value="scd2">
            <fieldset disabled={!canEdit} style={{ border: 0, padding: 0, margin: 0, minWidth: 0 }}>
            <Stack gap="sm">
              <Group justify="space-between" align="center">
                <Text size="xs" c="dimmed">
                  Generate non-overlapping Slowly Changing Dimension (SCD Type 2) effective-dated history chains per entity, with <code>9999-12-31</code> and current flag on the latest version.
                </Text>
                <Switch
                  size="xs"
                  label="Enable SCD Type 2"
                  checked={tableCfg.scd2 != null}
                  onChange={(e) => {
                    if (e.currentTarget.checked) {
                      const dateCols = table.columns
                        .filter((c) => c.logicalType === 'DATE' || c.logicalType === 'TIMESTAMP')
                        .map((c) => c.name);
                      updateTableConfig({
                        scd2: {
                          entityKeyColumn: allColNames[0],
                          effectiveDateColumn: dateCols[0] ?? '',
                          expirationDateColumn: dateCols[1] ?? dateCols[0] ?? '',
                          openEndDate: '9999-12-31',
                          minVersions: 2,
                          maxVersions: 4,
                          startDate: 'TODAY-2y',
                          currentFlagTrue: 'Y',
                          currentFlagFalse: 'N',
                        },
                      });
                    } else {
                      updateTableConfig({ scd2: undefined });
                    }
                  }}
                />
              </Group>

              {tableCfg.scd2 && (
                <SimpleGrid cols={{ base: 1, sm: 2, md: 3 }} spacing="xs">
                  <Select
                    size="xs"
                    label="Entity Key Column (shared across versions)"
                    clearable
                    data={allColNames}
                    value={tableCfg.scd2.entityKeyColumn ?? null}
                    onChange={(v) => updateTableConfig({ scd2: { ...tableCfg.scd2!, entityKeyColumn: v ?? undefined } })}
                  />
                  <Select
                    size="xs"
                    label="Effective Date Column"
                    data={table.columns.filter((c) => c.logicalType === 'DATE' || c.logicalType === 'TIMESTAMP').map((c) => c.name)}
                    value={tableCfg.scd2.effectiveDateColumn || null}
                    onChange={(v) => updateTableConfig({ scd2: { ...tableCfg.scd2!, effectiveDateColumn: v ?? '' } })}
                  />
                  <Select
                    size="xs"
                    label="Expiration Date Column"
                    data={table.columns.filter((c) => c.logicalType === 'DATE' || c.logicalType === 'TIMESTAMP').map((c) => c.name)}
                    value={tableCfg.scd2.expirationDateColumn || null}
                    onChange={(v) => updateTableConfig({ scd2: { ...tableCfg.scd2!, expirationDateColumn: v ?? '' } })}
                  />
                  <Select
                    size="xs"
                    label="Current Flag Column (optional)"
                    clearable
                    data={allColNames}
                    value={tableCfg.scd2.currentFlagColumn ?? null}
                    onChange={(v) => updateTableConfig({ scd2: { ...tableCfg.scd2!, currentFlagColumn: v ?? undefined } })}
                  />
                  <TextInput
                    size="xs"
                    label="Open End Date"
                    ff="monospace"
                    value={tableCfg.scd2.openEndDate ?? '9999-12-31'}
                    onChange={(e) => updateTableConfig({ scd2: { ...tableCfg.scd2!, openEndDate: e.currentTarget.value } })}
                  />
                  <TextInput
                    size="xs"
                    label="History Start Date"
                    ff="monospace"
                    value={tableCfg.scd2.startDate ?? 'TODAY-2y'}
                    onChange={(e) => updateTableConfig({ scd2: { ...tableCfg.scd2!, startDate: e.currentTarget.value } })}
                  />
                  <NumberInput
                    size="xs"
                    label="Min Versions / Entity"
                    min={1}
                    max={20}
                    value={tableCfg.scd2.minVersions ?? 2}
                    onChange={(v) => updateTableConfig({ scd2: { ...tableCfg.scd2!, minVersions: Number(v) || 1 } })}
                  />
                  <NumberInput
                    size="xs"
                    label="Max Versions / Entity"
                    min={1}
                    max={20}
                    value={tableCfg.scd2.maxVersions ?? 4}
                    onChange={(v) => updateTableConfig({ scd2: { ...tableCfg.scd2!, maxVersions: Number(v) || 2 } })}
                  />
                  <Group grow>
                    <TextInput
                      size="xs"
                      label="Current = True"
                      value={tableCfg.scd2.currentFlagTrue ?? 'Y'}
                      onChange={(e) => updateTableConfig({ scd2: { ...tableCfg.scd2!, currentFlagTrue: e.currentTarget.value } })}
                    />
                    <TextInput
                      size="xs"
                      label="Current = False"
                      value={tableCfg.scd2.currentFlagFalse ?? 'N'}
                      onChange={(e) => updateTableConfig({ scd2: { ...tableCfg.scd2!, currentFlagFalse: e.currentTarget.value } })}
                    />
                  </Group>
                </SimpleGrid>
              )}
            </Stack>
            </fieldset>
          </Tabs.Panel>

          <Tabs.Panel value="rollups">
            <Stack gap="sm">
              <Text size="xs" c="dimmed">
                Automatically update a parent column using <code>SUM</code>, <code>COUNT</code>, <code>MIN</code>, <code>MAX</code>, <code>AVG</code>, <code>FIRST</code>, or <code>LAST</code> of its child rows (with optional <code>WHERE</code> filter, <code>ORDER BY</code> column, and 3-level bottom-up cascading).
              </Text>
              {(tableCfg.rollups ?? []).map((r, idx) => (
                <Group
                  key={idx}
                  justify="space-between"
                  px="sm"
                  py={6}
                  style={{ border: '1px solid var(--sdg-border)', borderRadius: 8 }}
                >
                  <Group gap="xs" wrap="wrap">
                    <Badge size="xs" color="indigo" variant="filled">
                      {r.function}
                    </Badge>
                    <Text size="xs" ff="monospace" fw={600}>
                      {r.targetColumn} = {r.function}({r.childTable}
                      {r.childColumn ? `.${r.childColumn}` : '.*'})
                      {r.where ? ` WHERE ${r.where}` : ''}
                      {r.orderByColumn ? ` ORDER BY ${r.orderByColumn}` : ''}
                    </Text>
                  </Group>
                  {canEdit && (
                    <ActionIcon className="sdg-danger-hover"
                      size="sm"
                      variant="subtle"
                      color="gray"
                      onClick={() =>
                        updateTableConfig({
                          rollups: (tableCfg.rollups ?? []).filter((_, i) => i !== idx),
                        })
                      }
                    >
                      <Trash2 size={14} />
                    </ActionIcon>
                  )}
                </Group>
              ))}
              {!canEdit ? (
                (tableCfg.rollups ?? []).length === 0 && (
                  <Text size="xs" c="dimmed" fs="italic">
                    No parent rollups configured on this table.
                  </Text>
                )
              ) : childTables.length === 0 ? (
                <EmptyState
                  compact
                  icon={<Calculator size={16} />}
                  title="No child tables reference this table"
                  description="Parent rollups aggregate values from child tables (such as summing line_total into total_amount)."
                />
              ) : (tableCfg.rollups ?? []).length === 0 && !showAddRollupForm ? (
                <EmptyState
                  compact
                  icon={<Calculator size={16} />}
                  title="No parent rollups configured"
                  description="Automatically balance totals, counts, or FIRST/LAST child dates across up to 3 cascading tiers."
                  action={
                    <Button size="xs" variant="light" leftSection={<Plus size={13} />} onClick={() => setShowAddRollupForm(true)}>
                      Add Parent Rollup
                    </Button>
                  }
                />
              ) : (
                <Group align="flex-end" gap="xs" wrap="wrap">
                  <Select
                    size="xs"
                    label="Parent Column"
                    placeholder="total_amount"
                    w={160}
                    data={newRollupFn === 'FIRST' || newRollupFn === 'LAST' || newRollupFn === 'MIN' || newRollupFn === 'MAX' ? allColNames : numericTargetCols}
                    value={newRollupTarget}
                    onChange={setNewRollupTarget}
                  />
                  <Select
                    size="xs"
                    label="Aggregate"
                    w={105}
                    data={['SUM', 'COUNT', 'AVG', 'MIN', 'MAX', 'FIRST', 'LAST']}
                    value={newRollupFn}
                    onChange={(v) => setNewRollupFn((v as RollupRuleConfig['function']) ?? 'SUM')}
                  />
                  <Select
                    size="xs"
                    label="Child Table"
                    placeholder="Select child table"
                    w={200}
                    data={childTables.map((t) => ({ value: formatTableId(t.id), label: formatSqlTableName(t.id) }))}
                    value={newRollupChild}
                    onChange={(v) => {
                      setNewRollupChild(v);
                      setNewRollupChildCol(null);
                      setNewRollupOrderBy(null);
                    }}
                  />
                  {newRollupFn !== 'COUNT' && (
                    <Select
                      size="xs"
                      label="Child Column"
                      placeholder="line_total"
                      w={145}
                      data={
                        newRollupFn === 'FIRST' || newRollupFn === 'LAST' || newRollupFn === 'MIN' || newRollupFn === 'MAX'
                          ? (selectedChildDef?.columns.map((c) => c.name) ?? [])
                          : numericChildCols
                      }
                      value={newRollupChildCol}
                      onChange={setNewRollupChildCol}
                      disabled={!selectedChildDef}
                    />
                  )}
                  <TextInput
                    size="xs"
                    label="Optional WHERE (SpEL)"
                    placeholder="#row['event_type'] == 'CLOSED'"
                    w={210}
                    value={newRollupWhere}
                    onChange={(e) => setNewRollupWhere(e.currentTarget.value)}
                  />
                  {(newRollupFn === 'FIRST' || newRollupFn === 'LAST') && (
                    <Select
                      size="xs"
                      label="Order By Column"
                      clearable
                      w={140}
                      data={selectedChildDef?.columns.map((c) => c.name) ?? []}
                      value={newRollupOrderBy}
                      onChange={setNewRollupOrderBy}
                      disabled={!selectedChildDef}
                    />
                  )}
                  <Button
                    size="xs"
                    variant="light"
                    leftSection={<Plus size={13} />}
                    disabled={!newRollupTarget || !newRollupChild || (newRollupFn !== 'COUNT' && !newRollupChildCol)}
                    onClick={handleAddRollup}
                  >
                    Add Rollup
                  </Button>
                </Group>
              )}
            </Stack>
          </Tabs.Panel>

          <Tabs.Panel value="scenarios">
            <Stack gap="sm">
              <Text size="xs" c="dimmed">
                Guarantee a specific number of rows matching targeted QA test personas (e.g., 20 VIP or overdue records).
              </Text>
              {(tableCfg.scenarios ?? []).map((sc, idx) => (
                <Group
                  key={idx}
                  justify="space-between"
                  px="sm"
                  py={6}
                  style={{ border: '1px solid var(--sdg-border)', borderRadius: 8 }}
                >
                  <Group gap="xs">
                    <Badge size="xs" color="gray" variant="light">
                      {sc.name}
                    </Badge>
                    <Badge size="xs" color="gray" variant="outline">
                      {sc.count} rows
                    </Badge>
                    <Text size="xs" ff="monospace" c="dimmed">
                      {Object.entries(sc.columnOverrides ?? {})
                        .map(([k, v]) => `${k}=${v.constantValue ?? v.type ?? ''}`)
                        .join(', ')}
                    </Text>
                  </Group>
                  {canEdit && (
                    <ActionIcon className="sdg-danger-hover"
                      size="sm"
                      variant="subtle"
                      color="gray"
                      onClick={() =>
                        updateTableConfig({
                          scenarios: (tableCfg.scenarios ?? []).filter((_, i) => i !== idx),
                        })
                      }
                    >
                      <Trash2 size={14} />
                    </ActionIcon>
                  )}
                </Group>
              ))}

              {!canEdit ? (
                (tableCfg.scenarios ?? []).length === 0 && (
                  <EmptyState
                    compact
                    icon={<FlaskConical size={16} />}
                    title="No QA scenarios configured"
                    description="QA scenarios guarantee specific edge-case test personas in every run."
                  />
                )
              ) : (tableCfg.scenarios ?? []).length === 0 && !showAddScenarioForm ? (
                <EmptyState
                  compact
                  icon={<FlaskConical size={16} />}
                  title="No QA scenarios yet"
                  description="Guarantee an exact count of targeted records (e.g., 25 delinquent VIPs or overdue invoices) on every run."
                  action={
                    <Button size="xs" variant="light" leftSection={<Plus size={13} />} onClick={() => setShowAddScenarioForm(true)}>
                      Add QA Scenario
                    </Button>
                  }
                />
              ) : (
              <Group align="flex-end" gap="xs" wrap="wrap">
                <TextInput
                  size="xs"
                  label="Scenario Name"
                  placeholder="vip_gold_customers"
                  w={170}
                  value={scenName}
                  onChange={(e) => setScenName(e.currentTarget.value)}
                />
                <NumberInput
                  size="xs"
                  label="Row Count"
                  w={90}
                  min={1}
                  value={scenCount}
                  onChange={(v) => setScenCount(Number(v) || 1)}
                />
                <Select
                  size="xs"
                  label="Override Column"
                  w={150}
                  data={allColNames}
                  value={scenCol}
                  onChange={setScenCol}
                />
                <TextInput
                  size="xs"
                  label="Fixed Value"
                  placeholder="PLATINUM"
                  w={140}
                  value={scenVal}
                  onChange={(e) => setScenVal(e.currentTarget.value)}
                />
                <Button
                  size="xs"
                  variant="light"
                  leftSection={<Plus size={13} />}
                  disabled={!scenName.trim() || !scenCol}
                  onClick={handleAddScenario}
                >
                  Add Scenario
                </Button>
              </Group>
              )}
            </Stack>
          </Tabs.Panel>
        </Tabs>
      </Card>

      {/* Live Sample Preview Card */}
      {preview && (
        <SamplePreviewCard
          preview={preview}
          activeColumn={editingColName}
          onSelectColumn={(colName) => {
            const colDef = table.columns.find((c) => c.name === colName);
            if (colDef && canEdit && !colDef.systemManaged && !fkColSet.has(colDef.name.toUpperCase())) {
              setAdvancedTab('columns');
              setEditingColName(colDef.name);
              setFocusedColName(colDef.name);
            }
          }}
          onHide={() => setPreview(null)}
        />
      )}

      {/* Slide-Out Column Rule Editor Drawer (mounted ONLY on narrower containers < 820px or outside Columns tab) */}
      {(!isWideStudio || advancedTab !== 'columns') && (
        <Drawer
          opened={editingCol != null}
          onClose={() => {
            setEditingColName(null);
            setColCheckExpr('');
            setColCheckName('');
          }}
          position="right"
          size="lg"
          title={
            editingCol ? (
              <Group gap="xs">
                <SlidersHorizontal size={16} />
                <Text fw={700} size="md">
                  {editingCol.name}
                </Text>
                <Badge size="xs" variant="light" color="gray" ff="monospace">
                  {formatSqlType(editingCol)}
                </Badge>
              </Group>
            ) : null
          }
        >
          {editingCol && renderInspectorBody(editingCol, editingRule, true)}
        </Drawer>
      )}
    </Stack>
  );
}
