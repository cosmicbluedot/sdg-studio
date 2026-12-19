import { useEffect, useMemo, useState } from 'react';
import {
  Accordion,
  ActionIcon,
  Alert,
  Badge,
  Button,
  Card,
  Code,
  Group,
  MultiSelect,
  NumberInput,
  Popover,
  ScrollArea,
  Select,
  SimpleGrid,
  Stack,
  Switch,
  Table,
  Text,
  TextInput,
  Tooltip,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import {
  ArrowDown,
  ArrowRight,
  ArrowUp,
  Calendar,
  Check,
  Eye,
  EyeOff,
  GitBranch,
  GitFork,
  KeyRound,
  Layers,
  Link2,
  ListTree,
  Pencil,
  Percent,
  Plus,
  RefreshCw,
  RotateCcw,
  ShieldCheck,
  Split,
  Trash2,
  TrendingUp,
  Workflow,
  X,
} from 'lucide-react';
import { api } from '../api';
import {
  formatSqlTableName,
  formatTableId,
  type BusinessInvariantConfig,
  type ColumnRuleConfig,
  type ExclusiveGroupConfig,
  type LifecycleChainConfig,
  type LifecycleStepConfig,
  type LogicalUniqueKeyConfig,
  type NonOverlappingRangeConfig,
  type ParentCardinalityRuleConfig,
  type PreviewResponse,
  type ProjectConfig,
  type RowInvariantConfig,
  type ScopedFkFallbackPolicy,
  type ScopedForeignKeyConfig,
  type SiblingSplitConfig,
  type StateMachineConfig,
  type StateMachineStateConfig,
  type StateMachineTransitionConfig,
  type TableConfig,
  type TableDef,
} from '../types';
import {
  formatSpelToPlainEnglish,
  VisualConditionBuilder,
  type ParentColumnSource,
} from './VisualConditionBuilder';
import { RULE_GUIDE_META, RuleExamplePopover } from './RuleExamplePopover';
import { LinkedColumnsEditor } from './LinkedColumnsEditor';
import {
  CategoricalDependenciesEditor,
  NullGroupsEditor,
  TimeSeriesDriftsEditor,
} from './AdvancedStatsRulesEditors';

const DAY_GAP_CURVE_OPTIONS = [
  { value: 'UNIFORM', label: 'Flat' },
  { value: 'EXPONENTIAL', label: 'Exponential' },
  { value: 'LOG_NORMAL', label: 'Log-Normal' },
  { value: 'NORMAL', label: 'Bell (Normal)' },
];

export type BusinessRuleSectionId =
  | 'cardinality'
  | 'lifecycle'
  | 'state-machine'
  | 'splits'
  | 'scoped-fk'
  | 'intervals'
  | 'xor'
  | 'unique'
  | 'row-rules'
  | 'linked-columns'
  | 'null-groups'
  | 'time-series'
  | 'cat-deps'
  | 'hierarchy';

interface BusinessRulesPanelProps {
  workspace?: string;
  projectConfig?: ProjectConfig;
  table: TableDef;
  allTables: TableDef[];
  tableConfig: TableConfig;
  canEdit: boolean;
  focusSection?: BusinessRuleSectionId | null;
  onUpdateTableConfig: (patch: Partial<TableConfig>) => void;
  onAddInvariant?: (inv: BusinessInvariantConfig) => void;
  onJumpToTable?: (tableKey: string) => void;
}

const SPLIT_MODE_OPTIONS = [
  { value: 'PARTITION', label: 'Split to Exact Total (e.g. 100%)' },
  { value: 'BALANCED_PAIRS', label: 'Double-Entry Balance (Debits = Credits)' },
];

function parseAnchorParentCol(expr?: string): string | null {
  if (!expr) return null;
  const m = /^#parent\s*\[\s*['"]([^'"]+)['"]\s*\]$/.exec(expr.trim());
  return m ? m[1] : null;
}

export function BusinessRulesPanel({
  workspace,
  projectConfig,
  table,
  allTables,
  tableConfig,
  canEdit,
  focusSection,
  onUpdateTableConfig,
  onAddInvariant,
  onJumpToTable,
}: BusinessRulesPanelProps) {
  const tableKey = formatTableId(table.id);
  const columnOptions = table.columns.map((c) => c.name);
  const nullableColumnOptions = table.columns.filter((c) => c.nullable).map((c) => c.name);
  const dateColumnOptions = table.columns
    .filter((c) => c.logicalType === 'DATE' || c.logicalType === 'TIMESTAMP')
    .map((c) => c.name);
  const numericColumnOptions = table.columns
    .filter((c) => ['INTEGER', 'BIGINT', 'DECIMAL', 'DOUBLE'].includes(c.logicalType))
    .map((c) => c.name);

  const externalParentFks = table.foreignKeys.filter(
    (fk) => formatTableId(fk.targetTable) !== tableKey
  );
  const hasParentFks = externalParentFks.length > 0;
  const parentTableOptions = Array.from(
    new Set(externalParentFks.map((fk) => formatTableId(fk.targetTable)))
  );
  const hasSelfRefFk = table.foreignKeys.some(
    (fk) => formatTableId(fk.targetTable) === tableKey
  );

  // Resolve primary driving parent table & ALL linked parent tables (multi-parent / junction table support!)
  const drivingParentKey =
    tableConfig.lifecycleChain?.parentTable ||
    tableConfig.stateMachine?.parentTable ||
    tableConfig.parentTable ||
    parentTableOptions[0] ||
    null;

  const parentSources = useMemo<ParentColumnSource[]>(() => {
    const out: ParentColumnSource[] = [];
    const seen = new Set<string>();
    for (const fk of externalParentFks) {
      const targetFq = formatTableId(fk.targetTable);
      const fkCol = fk.sourceColumns[0] ?? fk.targetTable.name;
      const dedupeKey = `${fkCol}::${targetFq}`;
      if (seen.has(dedupeKey)) continue;
      seen.add(dedupeKey);
      const parentDef = allTables.find(
        (t) => formatTableId(t.id) === targetFq || formatSqlTableName(t.id) === targetFq
      );
      if (!parentDef) continue;
      const isDriving =
        drivingParentKey != null &&
        (targetFq === drivingParentKey ||
          formatSqlTableName(parentDef.id) === drivingParentKey ||
          parentDef.id.name === drivingParentKey);
      out.push({
        fkColumn: fkCol,
        parentName: parentDef.id.name,
        isDriving,
        columns: parentDef.columns.map((c) => c.name),
      });
    }
    // Sort driving parent first
    out.sort((a, b) => Number(b.isDriving) - Number(a.isDriving));
    return out;
  }, [externalParentFks, allTables, drivingParentKey]);

  const drivingParentDef = useMemo(
    () =>
      drivingParentKey
        ? allTables.find(
            (t) =>
              formatTableId(t.id) === drivingParentKey ||
              formatSqlTableName(t.id) === drivingParentKey ||
              t.id.name === drivingParentKey
          ) ?? null
        : null,
    [allTables, drivingParentKey]
  );
  const parentColumnOptions = drivingParentDef?.columns.map((c) => c.name) ?? [];
  const parentDateColumnOptions = (drivingParentDef?.columns ?? [])
    .filter((c) => c.logicalType === 'DATE' || c.logicalType === 'TIMESTAMP')
    .map((c) => c.name);
  const parentNumericColumnOptions = (drivingParentDef?.columns ?? [])
    .filter((c) => ['INTEGER', 'BIGINT', 'DECIMAL', 'DOUBLE'].includes(c.logicalType))
    .map((c) => c.name);

  // Child tables referencing this table (for helpful jump links on root tables)
  const referencingChildTables = useMemo(
    () =>
      allTables.filter(
        (t) =>
          formatTableId(t.id) !== tableKey &&
          t.foreignKeys.some((fk) => formatTableId(fk.targetTable) === tableKey)
      ),
    [allTables, tableKey]
  );

  // Rule lists
  const pcrRules = tableConfig.parentCardinalityRules ?? [];
  const lifecycle = tableConfig.lifecycleChain;
  const stateMachine = tableConfig.stateMachine;
  const siblingSplits = tableConfig.siblingSplits ?? [];
  const scopedFks = tableConfig.scopedForeignKeys ?? [];
  const nonOverlappingRanges = tableConfig.nonOverlappingRanges ?? [];
  const exclusiveGroups = tableConfig.exclusiveGroups ?? [];
  const logicalUniques = tableConfig.logicalUniqueKeys ?? [];
  const rowInvariants = tableConfig.rowInvariants ?? [];
  const linkedColumns = tableConfig.linkedColumns ?? [];
  const nullGroups = tableConfig.nullGroups ?? [];
  const timeSeriesDrifts = tableConfig.timeSeriesDrifts ?? [];
  const categoricalDependencies = tableConfig.categoricalDependencies ?? [];
  const selfRef = tableConfig.selfRefHierarchy;

  // Controlled accordion state so clicking "Edit on Table" from overview focuses the exact rule section!
  const [openPanels, setOpenPanels] = useState<string[]>(() => {
    if (focusSection) return [focusSection];
    const open: string[] = [];
    if (pcrRules.length > 0) open.push('cardinality');
    if ((lifecycle?.steps?.length ?? 0) > 0) open.push('lifecycle');
    if ((stateMachine?.states?.length ?? 0) > 0) open.push('state-machine');
    if (siblingSplits.length > 0) open.push('splits');
    if (scopedFks.length > 0) open.push('scoped-fk');
    if (nonOverlappingRanges.length > 0) open.push('intervals');
    if (exclusiveGroups.length > 0) open.push('xor');
    if (logicalUniques.length > 0) open.push('unique');
    if (rowInvariants.length > 0) open.push('row-rules');
    if (linkedColumns.length > 0) open.push('linked-columns');
    if (nullGroups.length > 0) open.push('null-groups');
    if (timeSeriesDrifts.length > 0) open.push('time-series');
    if (categoricalDependencies.length > 0) open.push('cat-deps');
    if (selfRef != null) open.push('hierarchy');
    if (open.length === 0) open.push(hasParentFks ? 'cardinality' : 'unique');
    return open;
  });

  useEffect(() => {
    if (focusSection) {
      setOpenPanels((prev) => (prev.includes(focusSection) ? prev : [...prev, focusSection]));
    }
  }, [focusSection]);

  // Shared toggle & live rule preview
  const [autoVerify, setAutoVerify] = useState(true);
  const [confirmRemoveLifecycle, setConfirmRemoveLifecycle] = useState(false);
  const [confirmRemoveStateMachine, setConfirmRemoveStateMachine] = useState(false);
  const [rulePreview, setRulePreview] = useState<PreviewResponse | null>(null);
  const [rulePreviewLoading, setRulePreviewLoading] = useState(false);
  const [rulePreviewError, setRulePreviewError] = useState<string | null>(null);

  async function runRulePreview() {
    if (!workspace) return;
    setRulePreviewLoading(true);
    setRulePreviewError(null);
    try {
      const res = await api.previewTable(workspace, tableKey, 8, projectConfig);
      setRulePreview(res);
    } catch (e) {
      setRulePreviewError(String(e));
    } finally {
      setRulePreviewLoading(false);
    }
  }

  function showUndoDeleteNotification(label: string, restorePatch: Partial<TableConfig>) {
    const id = `undo-rule-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`;
    notifications.show({
      id,
      color: 'gray',
      autoClose: 6000,
      title: 'Rule removed',
      message: (
        <Group justify="space-between" gap="xs" wrap="nowrap">
          <Text size="xs">{label}</Text>
          <Button
            size="compact-xs"
            variant="light"
            color="indigo"
            leftSection={<RotateCcw size={11} />}
            onClick={() => {
              onUpdateTableConfig(restorePatch);
              notifications.hide(id);
            }}
          >
            Undo
          </Button>
        </Group>
      ),
    });
  }

  // Conditional Cardinality form + edit index
  const [editingPcrIdx, setEditingPcrIdx] = useState<number | null>(null);
  const [pcrName, setPcrName] = useState('');
  const [pcrWhen, setPcrWhen] = useState('');
  const [pcrMin, setPcrMin] = useState<number | string>(1);
  const [pcrMax, setPcrMax] = useState<number | string>(4);
  const [pcrDist, setPcrDist] = useState<string>('UNIFORM');
  const [pcrMean, setPcrMean] = useState<number | string>('');
  const [pcrDisp, setPcrDisp] = useState<number | string>('');
  const [pcrOvCol, setPcrOvCol] = useState<string | null>(null);
  const [pcrOvVal, setPcrOvVal] = useState('');

  // Lifecycle Step form + edit index
  const [editingStepIdx, setEditingStepIdx] = useState<number | null>(null);
  const [stepName, setStepName] = useState('');
  const [stepWhen, setStepWhen] = useState('');
  const [stepMin, setStepMin] = useState<number | string>(1);
  const [stepMax, setStepMax] = useState<number | string>(1);
  const [stepProb, setStepProb] = useState<number | string>('');
  const [stepGapMin, setStepGapMin] = useState<number | string>(0);
  const [stepGapMax, setStepGapMax] = useState<number | string>(30);
  const [stepGapDist, setStepGapDist] = useState<string>('UNIFORM');
  const [stepOvCol, setStepOvCol] = useState<string | null>(null);
  const [stepOvVal, setStepOvVal] = useState('');

  // Sibling split form + edit index
  const [editingSplitIdx, setEditingSplitIdx] = useState<number | null>(null);
  const [spName, setSpName] = useState('');
  const [spMode, setSpMode] = useState<'PARTITION' | 'BALANCED_PAIRS'>('PARTITION');
  const [spCol, setSpCol] = useState<string | null>(numericColumnOptions[0] ?? null);
  const [spTotal, setSpTotal] = useState<number | string>(100);
  const [spTotalExpr, setSpTotalExpr] = useState('');
  const [spMinShare, setSpMinShare] = useState<number | string>('');
  const [spDcCol, setSpDcCol] = useState<string | null>(null);

  // Exclusive group (XOR) form + edit index
  const [editingXorIdx, setEditingXorIdx] = useState<number | null>(null);
  const [xorName, setXorName] = useState('');
  const [xorCols, setXorCols] = useState<string[]>([]);
  const [xorReq, setXorReq] = useState(true);

  // Logical unique key form + edit index
  const [editingLukIdx, setEditingLukIdx] = useState<number | null>(null);
  const [lukName, setLukName] = useState('');
  const [lukCols, setLukCols] = useState<string[]>([]);
  const [lukWhere, setLukWhere] = useState('');

  // Row validation rule form + edit index
  const [editingRiIdx, setEditingRiIdx] = useState<number | null>(null);
  const [riName, setRiName] = useState('');
  const [riExpr, setRiExpr] = useState('');

  // Same-Owner (Scoped) Foreign Key form + edit index
  const [editingSfkIdx, setEditingSfkIdx] = useState<number | null>(null);
  const [sfkName, setSfkName] = useState('');
  const [sfkFkCol, setSfkFkCol] = useState<string | null>(null);
  const [sfkMatchCol, setSfkMatchCol] = useState<string | null>(null);
  const [sfkLocalCol, setSfkLocalCol] = useState<string | null>(null);
  const [sfkFallback, setSfkFallback] = useState<ScopedFkFallbackPolicy>('NULL_IF_NULLABLE');

  // Branching State Machine state form + edit index
  const [editingSmStateIdx, setEditingSmStateIdx] = useState<number | null>(null);
  const [smStateName, setSmStateName] = useState('');
  const [smTerminal, setSmTerminal] = useState(false);
  const [smGapMin, setSmGapMin] = useState<number | string>(1);
  const [smGapMax, setSmGapMax] = useState<number | string>(5);
  const [smGapDist, setSmGapDist] = useState<string>('UNIFORM');
  const [smTransitions, setSmTransitions] = useState<StateMachineTransitionConfig[]>([]);
  const [smTrTo, setSmTrTo] = useState('');
  const [smTrWeight, setSmTrWeight] = useState<number | string>(50);
  const [smTrWhen, setSmTrWhen] = useState('');

  // Non-Overlapping Date Intervals form + edit index
  const [editingNrIdx, setEditingNrIdx] = useState<number | null>(null);
  const [nrName, setNrName] = useState('');
  const [nrStartCol, setNrStartCol] = useState<string | null>(dateColumnOptions[0] ?? null);
  const [nrEndCol, setNrEndCol] = useState<string | null>(dateColumnOptions[1] ?? null);
  const [nrPartitionCols, setNrPartitionCols] = useState<string[]>([]);
  const [nrAnchorExpr, setNrAnchorExpr] = useState('');
  const [nrDurMin, setNrDurMin] = useState<number | string>(2);
  const [nrDurMax, setNrDurMax] = useState<number | string>(7);
  const [nrGapMin, setNrGapMin] = useState<number | string>(1);
  const [nrGapMax, setNrGapMax] = useState<number | string>(14);
  const [nrContiguous, setNrContiguous] = useState(false);
  const [nrBizDays, setNrBizDays] = useState(false);
  const [nrMaxConcurrent, setNrMaxConcurrent] = useState<number | string>(1);
  const [nrBlackouts, setNrBlackouts] = useState('');

  // Esc cancels any active inline rule edit
  const isEditingAny =
    editingPcrIdx != null ||
    editingStepIdx != null ||
    editingSplitIdx != null ||
    editingXorIdx != null ||
    editingLukIdx != null ||
    editingRiIdx != null ||
    editingSfkIdx != null ||
    editingSmStateIdx != null ||
    editingNrIdx != null;

  useEffect(() => {
    if (!isEditingAny) return;
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        resetPcrForm();
        resetStepForm();
        resetSplitForm();
        resetXorForm();
        resetLukForm();
        resetRiForm();
        resetSfkForm();
        resetSmStateForm();
        resetNrForm();
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [isEditingAny]);

  // ---- Handlers: Conditional Cardinality ----
  function resetPcrForm() {
    setEditingPcrIdx(null);
    setPcrName('');
    setPcrWhen('');
    setPcrMin(1);
    setPcrMax(4);
    setPcrDist('UNIFORM');
    setPcrMean('');
    setPcrDisp('');
    setPcrOvCol(null);
    setPcrOvVal('');
  }

  function startEditPcr(idx: number) {
    const r = pcrRules[idx];
    setEditingPcrIdx(idx);
    setPcrName(r.name ?? '');
    setPcrWhen(r.when ?? '');
    setPcrMin(r.minPerParent);
    setPcrMax(r.maxPerParent);
    setPcrDist(r.cardinalityDistribution ?? 'UNIFORM');
    setPcrMean(r.cardinalityMean ?? '');
    setPcrDisp(r.cardinalityDispersion ?? '');
    const firstOv = r.columnOverrides ? Object.entries(r.columnOverrides)[0] : undefined;
    setPcrOvCol(firstOv ? firstOv[0] : null);
    setPcrOvVal(firstOv ? String(firstOv[1].constantValue ?? '') : '');
  }

  function saveCardinalityRule() {
    if (!canEdit) return;
    const overrides: Record<string, ColumnRuleConfig> = {};
    if (pcrOvCol && pcrOvVal.trim()) {
      overrides[pcrOvCol] = { type: 'CONSTANT', constantValue: pcrOvVal.trim() };
    }
    const min = Number(pcrMin) || 0;
    const max = Math.max(min, Number(pcrMax) || 0);
    const name = pcrName.trim() || `Rule ${editingPcrIdx != null ? editingPcrIdx + 1 : pcrRules.length + 1}`;
    const next: ParentCardinalityRuleConfig = {
      name,
      when: pcrWhen.trim() || undefined,
      minPerParent: min,
      maxPerParent: max,
      cardinalityDistribution:
        pcrDist === 'UNIFORM' ? undefined : (pcrDist as ParentCardinalityRuleConfig['cardinalityDistribution']),
      cardinalityMean: pcrDist !== 'UNIFORM' && pcrMean !== '' ? Number(pcrMean) : undefined,
      cardinalityDispersion: pcrDist === 'NEGATIVE_BINOMIAL' && pcrDisp !== '' ? Number(pcrDisp) : undefined,
      columnOverrides: Object.keys(overrides).length > 0 ? overrides : undefined,
    };
    const updatedList =
      editingPcrIdx != null
        ? pcrRules.map((item, i) => (i === editingPcrIdx ? next : item))
        : [...pcrRules, next];
    onUpdateTableConfig({
      parentTable: tableConfig.parentTable || drivingParentKey || undefined,
      parentCardinalityRules: updatedList,
    });
    if (editingPcrIdx == null && autoVerify && onAddInvariant && drivingParentKey) {
      onAddInvariant({
        name: `Verify: ${name}`,
        type: 'PARENT_CHILD_CARDINALITY',
        table: drivingParentKey,
        childTable: tableKey,
        when: pcrWhen.trim() ? pcrWhen.trim().replace(/#parent\[/g, '#row[') : undefined,
        minCount: min,
        maxCount: max,
      });
    }
    resetPcrForm();
  }

  // ---- Handlers: Lifecycle Steps ----
  function updateLifecycle(patch: Partial<LifecycleChainConfig>) {
    const base: LifecycleChainConfig = lifecycle ?? { steps: [] };
    onUpdateTableConfig({ lifecycleChain: { ...base, ...patch } });
  }

  function resetStepForm() {
    setEditingStepIdx(null);
    setStepName('');
    setStepWhen('');
    setStepMin(1);
    setStepMax(1);
    setStepProb('');
    setStepGapMin(0);
    setStepGapMax(30);
    setStepGapDist('UNIFORM');
    setStepOvCol(null);
    setStepOvVal('');
  }

  function startEditStep(idx: number) {
    if (!lifecycle) return;
    const s = lifecycle.steps[idx];
    setEditingStepIdx(idx);
    setStepName(s.name ?? '');
    setStepWhen(s.when ?? '');
    setStepMin(s.minCount);
    setStepMax(s.maxCount);
    setStepProb(s.probability != null ? Math.round(s.probability * 100) : '');
    setStepGapMin(s.dayGapMin ?? 0);
    setStepGapMax(s.dayGapMax ?? 30);
    setStepGapDist(s.dayGapDistribution ?? 'UNIFORM');
    const firstOv = s.columnOverrides ? Object.entries(s.columnOverrides)[0] : undefined;
    setStepOvCol(firstOv ? firstOv[0] : null);
    setStepOvVal(firstOv ? String(firstOv[1].constantValue ?? '') : '');
  }

  function saveLifecycleStep() {
    if (!canEdit) return;
    const prevOverrides =
      editingStepIdx != null && lifecycle?.steps[editingStepIdx]?.columnOverrides
        ? { ...lifecycle.steps[editingStepIdx].columnOverrides }
        : {};
    if (stepOvCol && stepOvVal.trim()) {
      prevOverrides[stepOvCol] = { type: 'CONSTANT', constantValue: stepOvVal.trim() };
    }
    const prevStep = editingStepIdx != null ? lifecycle?.steps[editingStepIdx] : undefined;
    const next: LifecycleStepConfig = {
      name: stepName.trim() || `Step ${editingStepIdx != null ? editingStepIdx + 1 : (lifecycle?.steps?.length ?? 0) + 1}`,
      when: stepWhen.trim() || undefined,
      minCount: Number(stepMin) || 0,
      maxCount: Math.max(Number(stepMin) || 0, Number(stepMax) || 0),
      probability: stepProb !== '' ? Math.min(1, Math.max(0, Number(stepProb) / 100)) : undefined,
      dayGapMin: Number(stepGapMin) || 0,
      dayGapMax: Math.max(Number(stepGapMin) || 0, Number(stepGapMax) || 0),
      dayGapDistribution:
        stepGapDist === 'UNIFORM' ? undefined : (stepGapDist as LifecycleStepConfig['dayGapDistribution']),
      dayGapMedian: stepGapDist === 'UNIFORM' ? undefined : prevStep?.dayGapMedian,
      dayGapP90: stepGapDist === 'UNIFORM' ? undefined : prevStep?.dayGapP90,
      columnOverrides: Object.keys(prevOverrides).length > 0 ? prevOverrides : undefined,
    };
    const steps = lifecycle?.steps ?? [];
    const updatedSteps =
      editingStepIdx != null
        ? steps.map((item, i) => (i === editingStepIdx ? next : item))
        : [...steps, next];
    updateLifecycle({
      parentTable: lifecycle?.parentTable || drivingParentKey || undefined,
      steps: updatedSteps,
    });
    resetStepForm();
  }

  function moveLifecycleStep(idx: number, delta: -1 | 1) {
    if (!lifecycle) return;
    const target = idx + delta;
    if (target < 0 || target >= lifecycle.steps.length) return;
    const copy = [...lifecycle.steps];
    const [moved] = copy.splice(idx, 1);
    copy.splice(target, 0, moved);
    updateLifecycle({ steps: copy });
  }

  function removeLifecycleStep(idx: number) {
    if (!lifecycle) return;
    const prev = lifecycle;
    const removed = lifecycle.steps[idx];
    const remaining = lifecycle.steps.filter((_, i) => i !== idx);
    onUpdateTableConfig({
      lifecycleChain: remaining.length > 0 ? { ...lifecycle, steps: remaining } : undefined,
    });
    if (editingStepIdx === idx) resetStepForm();
    showUndoDeleteNotification(`Removed step "${removed?.name || `Step ${idx + 1}`}"`, { lifecycleChain: prev });
  }

  // ---- Handlers: Sibling Splits ----
  function resetSplitForm() {
    setEditingSplitIdx(null);
    setSpName('');
    setSpMode('PARTITION');
    setSpCol(numericColumnOptions[0] ?? null);
    setSpTotal(100);
    setSpTotalExpr('');
    setSpMinShare('');
    setSpDcCol(null);
  }

  function startEditSplit(idx: number) {
    const s = siblingSplits[idx];
    setEditingSplitIdx(idx);
    setSpName(s.name ?? '');
    setSpMode(s.mode ?? 'PARTITION');
    setSpCol(s.column);
    setSpTotal(s.targetTotal ?? 100);
    setSpTotalExpr(s.targetTotalExpression ?? '');
    setSpMinShare(s.minShare ?? '');
    setSpDcCol(s.debitCreditColumn ?? null);
  }

  function saveSiblingSplit() {
    if (!canEdit || !spCol) return;
    const name = spName.trim() || `${spMode} on ${spCol}`;
    const totalNum = spTotalExpr.trim() ? undefined : spTotal !== '' ? Number(spTotal) : undefined;
    const next: SiblingSplitConfig = {
      name,
      mode: spMode,
      column: spCol,
      targetTotal: totalNum,
      targetTotalExpression: spTotalExpr.trim() || undefined,
      minShare: spMinShare !== '' ? Number(spMinShare) : undefined,
      debitCreditColumn: spMode === 'BALANCED_PAIRS' && spDcCol ? spDcCol : undefined,
    };
    const updated =
      editingSplitIdx != null
        ? siblingSplits.map((item, i) => (i === editingSplitIdx ? next : item))
        : [...siblingSplits, next];
    onUpdateTableConfig({ siblingSplits: updated });
    if (editingSplitIdx == null && autoVerify && onAddInvariant && spMode === 'PARTITION' && totalNum != null) {
      onAddInvariant({
        name: `Verify: ${name}`,
        type: 'SIBLING_SUM',
        table: tableKey,
        sumColumn: spCol,
        expectedTotal: totalNum,
        tolerance: 0,
      });
    }
    resetSplitForm();
  }

  // ---- Handlers: XOR ----
  function resetXorForm() {
    setEditingXorIdx(null);
    setXorName('');
    setXorCols([]);
    setXorReq(true);
  }

  function startEditXor(idx: number) {
    const eg = exclusiveGroups[idx];
    setEditingXorIdx(idx);
    setXorName(eg.name ?? '');
    setXorCols(eg.columns ?? []);
    setXorReq(eg.required !== false);
  }

  function saveExclusiveGroup() {
    if (!canEdit || xorCols.length < 2) return;
    const name = xorName.trim() || `XOR (${xorCols.join(' / ')})`;
    const next: ExclusiveGroupConfig = { name, columns: xorCols, required: xorReq };
    const updated =
      editingXorIdx != null
        ? exclusiveGroups.map((item, i) => (i === editingXorIdx ? next : item))
        : [...exclusiveGroups, next];
    onUpdateTableConfig({ exclusiveGroups: updated });
    if (editingXorIdx == null && autoVerify && onAddInvariant) {
      onAddInvariant({
        name: `Verify: ${name}`,
        type: 'EXCLUSIVE_GROUP',
        table: tableKey,
        columns: xorCols,
        required: xorReq,
      });
    }
    resetXorForm();
  }

  // ---- Handlers: Logical Unique Keys ----
  function resetLukForm() {
    setEditingLukIdx(null);
    setLukName('');
    setLukCols([]);
    setLukWhere('');
  }

  function startEditLuk(idx: number) {
    const luk = logicalUniques[idx];
    setEditingLukIdx(idx);
    setLukName(luk.name ?? '');
    setLukCols(luk.columns ?? []);
    setLukWhere(luk.where ?? '');
  }

  function saveLogicalUnique() {
    if (!canEdit || lukCols.length === 0) return;
    const name = lukName.trim() || `Unique (${lukCols.join(', ')})`;
    const next: LogicalUniqueKeyConfig = {
      name,
      columns: lukCols,
      where: lukWhere.trim() || undefined,
    };
    const updated =
      editingLukIdx != null
        ? logicalUniques.map((item, i) => (i === editingLukIdx ? next : item))
        : [...logicalUniques, next];
    onUpdateTableConfig({ logicalUniqueKeys: updated });
    if (editingLukIdx == null && autoVerify && onAddInvariant) {
      onAddInvariant({
        name: `Verify: ${name}`,
        type: 'LOGICAL_UNIQUE',
        table: tableKey,
        columns: lukCols,
        when: lukWhere.trim() || undefined,
      });
    }
    resetLukForm();
  }

  // ---- Handlers: Row Validation Rules ----
  function resetRiForm() {
    setEditingRiIdx(null);
    setRiName('');
    setRiExpr('');
  }

  function startEditRi(idx: number) {
    const ri = rowInvariants[idx];
    setEditingRiIdx(idx);
    setRiName(ri.name ?? '');
    setRiExpr(ri.expression ?? '');
  }

  function saveRowInvariant() {
    if (!canEdit || !riExpr.trim()) return;
    const name = riName.trim() || `Row Rule ${editingRiIdx != null ? editingRiIdx + 1 : rowInvariants.length + 1}`;
    const next: RowInvariantConfig = { name, expression: riExpr.trim() };
    const updated =
      editingRiIdx != null
        ? rowInvariants.map((item, i) => (i === editingRiIdx ? next : item))
        : [...rowInvariants, next];
    onUpdateTableConfig({ rowInvariants: updated });
    if (editingRiIdx == null && autoVerify && onAddInvariant) {
      onAddInvariant({
        name: `Verify: ${name}`,
        type: 'ROW_PREDICATE',
        table: tableKey,
        expression: riExpr.trim(),
      });
    }
    resetRiForm();
  }

  // ---- Handlers: Same-Owner (Scoped) Foreign Keys ----
  const scopedFkTargetCols = useMemo(() => {
    if (!sfkFkCol) return [];
    const matchedFk = externalParentFks.find((fk) => fk.sourceColumns[0] === sfkFkCol);
    if (!matchedFk) return [];
    const targetFq = formatTableId(matchedFk.targetTable);
    const targetDef = allTables.find(
      (t) => formatTableId(t.id) === targetFq || formatSqlTableName(t.id) === targetFq
    );
    return targetDef?.columns.map((c) => c.name) ?? [];
  }, [sfkFkCol, externalParentFks, allTables]);

  function resetSfkForm() {
    setEditingSfkIdx(null);
    setSfkName('');
    setSfkFkCol(null);
    setSfkMatchCol(null);
    setSfkLocalCol(null);
    setSfkFallback('NULL_IF_NULLABLE');
  }

  function startEditSfk(idx: number) {
    const sfk = scopedFks[idx];
    setEditingSfkIdx(idx);
    setSfkName(sfk.name ?? '');
    setSfkFkCol(sfk.fkColumns[0] ?? null);
    setSfkMatchCol(sfk.matchColumn ?? null);
    setSfkLocalCol(sfk.localColumn ?? null);
    setSfkFallback(sfk.fallbackPolicy ?? 'NULL_IF_NULLABLE');
  }

  function saveScopedFk() {
    if (!canEdit || !sfkFkCol || !sfkMatchCol || !sfkLocalCol) return;
    const matchedFk = externalParentFks.find((fk) => fk.sourceColumns[0] === sfkFkCol);
    const fkCols = matchedFk ? matchedFk.sourceColumns : [sfkFkCol];
    const name = sfkName.trim() || `${sfkFkCol} matches ${sfkLocalCol}`;
    const next: ScopedForeignKeyConfig = {
      name,
      fkColumns: fkCols,
      matchColumn: sfkMatchCol,
      localColumn: sfkLocalCol,
      fallbackPolicy: sfkFallback,
    };
    const updated =
      editingSfkIdx != null
        ? scopedFks.map((item, i) => (i === editingSfkIdx ? next : item))
        : [...scopedFks, next];
    onUpdateTableConfig({ scopedForeignKeys: updated });
    if (editingSfkIdx == null && autoVerify && onAddInvariant) {
      onAddInvariant({
        name: `Verify: ${name}`,
        type: 'SCOPED_FK',
        table: tableKey,
        fkColumns: fkCols,
        matchColumn: sfkMatchCol,
        localColumn: sfkLocalCol,
      });
    }
    resetSfkForm();
  }

  // ---- Handlers: Branching State Machine ----
  function updateStateMachine(patch: Partial<StateMachineConfig>) {
    const base: StateMachineConfig = stateMachine ?? {
      stateColumn: columnOptions.find((c) => /status|state|stage|event/i.test(c)) ?? columnOptions[0] ?? 'status',
      initialState: '',
      maxTransitions: 12,
      maxVisitsPerState: 2,
      states: [],
    };
    onUpdateTableConfig({ stateMachine: { ...base, ...patch } });
  }

  function resetSmStateForm() {
    setEditingSmStateIdx(null);
    setSmStateName('');
    setSmTerminal(false);
    setSmGapMin(1);
    setSmGapMax(5);
    setSmGapDist('UNIFORM');
    setSmTransitions([]);
    setSmTrTo('');
    setSmTrWeight(50);
    setSmTrWhen('');
  }

  function startEditSmState(idx: number) {
    const st = (stateMachine?.states ?? [])[idx];
    if (!st) return;
    setEditingSmStateIdx(idx);
    setSmStateName(st.name);
    setSmTerminal(Boolean(st.terminal));
    setSmGapMin(st.dayGapMin ?? 1);
    setSmGapMax(st.dayGapMax ?? 5);
    setSmGapDist(st.dayGapDistribution ?? 'UNIFORM');
    setSmTransitions(st.transitions ? [...st.transitions] : []);
    setSmTrTo('');
    setSmTrWeight(50);
    setSmTrWhen('');
  }

  function addDraftTransition() {
    if (!smTrTo.trim()) return;
    setSmTransitions((prev) => [
      ...prev,
      { to: smTrTo.trim(), weight: Math.max(1, Number(smTrWeight) || 1), when: smTrWhen.trim() || undefined },
    ]);
    setSmTrTo('');
    setSmTrWeight(50);
    setSmTrWhen('');
  }

  function saveSmState() {
    if (!canEdit || !smStateName.trim()) return;
    const gMin = Math.max(0, Number(smGapMin) || 0);
    const gMax = Math.max(gMin, Number(smGapMax) || gMin);
    const prevState = editingSmStateIdx != null ? (stateMachine?.states ?? [])[editingSmStateIdx] : undefined;
    const nextState: StateMachineStateConfig = {
      name: smStateName.trim(),
      terminal: smTerminal || undefined,
      dayGapMin: gMin,
      dayGapMax: gMax,
      dayGapDistribution:
        smGapDist === 'UNIFORM' ? undefined : (smGapDist as StateMachineStateConfig['dayGapDistribution']),
      dayGapMedian: smGapDist === 'UNIFORM' ? undefined : prevState?.dayGapMedian,
      dayGapP90: smGapDist === 'UNIFORM' ? undefined : prevState?.dayGapP90,
      columnOverrides: prevState?.columnOverrides,
      transitions: smTerminal ? [] : smTransitions,
    };
    const currentStates = stateMachine?.states ?? [];
    const nextStates =
      editingSmStateIdx != null
        ? currentStates.map((s, i) => (i === editingSmStateIdx ? nextState : s))
        : [...currentStates, nextState];
    const nextInitial = stateMachine?.initialState || nextStates[0]?.name || nextState.name;
    const effectiveStateCol =
      stateMachine?.stateColumn || columnOptions.find((c) => /status|state|stage|event/i.test(c)) || columnOptions[0] || 'status';
    const isFirstState = currentStates.length === 0 && editingSmStateIdx == null;
    updateStateMachine({
      parentTable: stateMachine?.parentTable || drivingParentKey || undefined,
      stateColumn: effectiveStateCol,
      initialState: nextInitial,
      states: nextStates,
    });
    if (isFirstState && autoVerify && onAddInvariant) {
      onAddInvariant({
        name: `Verify state machine on ${table.id.name}`,
        type: 'STATE_MACHINE',
        table: tableKey,
        stateColumn: effectiveStateCol,
        orderByColumn: stateMachine?.sequenceColumn || undefined,
        monotonicDateColumn: stateMachine?.dateColumn || undefined,
        initialState: nextInitial,
      });
    }
    resetSmStateForm();
  }

  function removeSmState(idx: number) {
    const prev = stateMachine;
    if (!prev) return;
    const nextStates = prev.states.filter((_, i) => i !== idx);
    onUpdateTableConfig({
      stateMachine: nextStates.length > 0 ? { ...prev, states: nextStates } : undefined,
    });
    if (editingSmStateIdx === idx) resetSmStateForm();
    showUndoDeleteNotification(`Removed state "${prev.states[idx]?.name}"`, { stateMachine: prev });
  }

  // ---- Handlers: Non-Overlapping Date Intervals ----
  function resetNrForm() {
    setEditingNrIdx(null);
    setNrName('');
    setNrStartCol(dateColumnOptions[0] ?? null);
    setNrEndCol(dateColumnOptions[1] ?? null);
    setNrPartitionCols([]);
    setNrAnchorExpr('');
    setNrDurMin(2);
    setNrDurMax(7);
    setNrGapMin(1);
    setNrGapMax(14);
    setNrContiguous(false);
    setNrBizDays(false);
    setNrMaxConcurrent(1);
    setNrBlackouts('');
  }

  function startEditNr(idx: number) {
    const nr = nonOverlappingRanges[idx];
    setEditingNrIdx(idx);
    setNrName(nr.name ?? '');
    setNrStartCol(nr.startColumn ?? null);
    setNrEndCol(nr.endColumn ?? null);
    setNrPartitionCols(nr.partitionColumns ?? []);
    setNrAnchorExpr(nr.anchorDateExpression ?? '');
    setNrDurMin(nr.minDurationDays ?? 2);
    setNrDurMax(nr.maxDurationDays ?? 7);
    setNrGapMin(nr.minGapDays ?? 1);
    setNrGapMax(nr.maxGapDays ?? 14);
    setNrContiguous(Boolean(nr.contiguous));
    setNrBizDays(Boolean(nr.businessDaysOnly));
    setNrMaxConcurrent(nr.maxConcurrent ?? 1);
    setNrBlackouts((nr.blackoutDates ?? []).join(', '));
  }

  function saveNonOverlappingRange() {
    if (!canEdit || !nrStartCol || !nrEndCol || nrStartCol === nrEndCol) return;
    const dMin = Math.max(0, Number(nrDurMin) || 0);
    const dMax = Math.max(dMin, Number(nrDurMax) || dMin);
    const gMin = Math.max(0, Number(nrGapMin) || 0);
    const gMax = Math.max(gMin, Number(nrGapMax) || gMin);
    const maxConc = Math.max(1, Number(nrMaxConcurrent) || 1);
    const blackouts = nrBlackouts
      .split(',')
      .map((s) => s.trim())
      .filter(Boolean);
    const name = nrName.trim() || `No overlap on ${nrStartCol}..${nrEndCol}`;
    const next: NonOverlappingRangeConfig = {
      name,
      parentTable: drivingParentKey || undefined,
      partitionColumns: nrPartitionCols.length > 0 ? nrPartitionCols : undefined,
      startColumn: nrStartCol,
      endColumn: nrEndCol,
      anchorDateExpression: nrAnchorExpr.trim() || undefined,
      minDurationDays: dMin,
      maxDurationDays: dMax,
      minGapDays: nrContiguous ? 0 : gMin,
      maxGapDays: nrContiguous ? 0 : gMax,
      contiguous: nrContiguous || undefined,
      businessDaysOnly: nrBizDays || undefined,
      maxConcurrent: maxConc,
      blackoutDates: blackouts.length > 0 ? blackouts : undefined,
    };
    const updated =
      editingNrIdx != null
        ? nonOverlappingRanges.map((item, i) => (i === editingNrIdx ? next : item))
        : [...nonOverlappingRanges, next];
    onUpdateTableConfig({ nonOverlappingRanges: updated });
    if (editingNrIdx == null && autoVerify && onAddInvariant) {
      onAddInvariant({
        name: `Verify: ${name}`,
        type: 'NON_OVERLAPPING_RANGE',
        table: tableKey,
        columns: nrPartitionCols.length > 0 ? nrPartitionCols : undefined,
        startColumn: nrStartCol,
        endColumn: nrEndCol,
        maxConcurrent: maxConc,
      });
    }
    resetNrForm();
  }

  // Friendly Start Anchor Date dropdown options for Lifecycle Chains
  const anchorParentCol = parseAnchorParentCol(lifecycle?.anchorDateExpression);
  const anchorDropdownData = [
    { value: '__NONE__', label: 'Run Reference Date (Today)' },
    ...parentDateColumnOptions.map((c) => ({
      value: `col::${c}`,
      label: `Start from ${drivingParentDef?.id.name ?? 'parent'}.${c}`,
    })),
  ];
  const anchorDropdownValue = anchorParentCol
    ? `col::${anchorParentCol}`
    : !lifecycle?.anchorDateExpression
      ? '__NONE__'
      : null;

  // Friendly Parent Column Total dropdown for Exact Total Splits
  const splitParentCol = parseAnchorParentCol(spTotalExpr);
  const splitParentDropdownData = [
    { value: '__FIXED__', label: 'Use Fixed Total Above' },
    ...parentNumericColumnOptions.map((c) => ({
      value: `col::${c}`,
      label: `Match ${drivingParentDef?.id.name ?? 'parent'}.${c}`,
    })),
  ];
  const splitParentDropdownValue = splitParentCol
    ? `col::${splitParentCol}`
    : !spTotalExpr.trim()
      ? '__FIXED__'
      : null;

  return (
    <Stack gap="sm">
      {!hasParentFks ? (
        <Alert variant="light" color="indigo" icon={<ShieldCheck size={16} />}>
          <Stack gap={6}>
            <Group justify="space-between" wrap="wrap" gap="xs">
              <Text size="xs" style={{ flex: 1 }}>
                <strong>{table.id.name}</strong> is a <strong>parent / root table</strong> (no outgoing parent foreign keys).
                Parent-child rules like Conditional Child Counts, Lifecycles, and 100% Splits are configured on its{' '}
                <strong>child tables</strong>:
              </Text>
              {workspace && (
                <Button
                  size="compact-xs"
                  variant="white"
                  color="indigo"
                  leftSection={<Eye size={12} />}
                  loading={rulePreviewLoading}
                  onClick={runRulePreview}
                >
                  Preview Sample Rows
                </Button>
              )}
            </Group>
            {referencingChildTables.length > 0 && onJumpToTable && (
              <Group gap={6} wrap="wrap">
                {referencingChildTables.map((ct) => (
                  <Button
                    key={formatTableId(ct.id)}
                    size="compact-xs"
                    variant="white"
                    color="indigo"
                    rightSection={<ArrowRight size={11} />}
                    onClick={() => onJumpToTable(formatTableId(ct.id))}
                  >
                    {ct.id.name}
                  </Button>
                ))}
              </Group>
            )}
          </Stack>
        </Alert>
      ) : (
        <Group justify="space-between" wrap="wrap" gap="xs">
          <Group gap="xs" wrap="wrap">
            {parentSources.length > 1 ? (
              <>
                <Badge size="xs" color="indigo" variant="light">
                  Multi-Parent Table ({parentSources.length} parents)
                </Badge>
                <Text size="xs" c="dimmed">
                  Primary driver:
                </Text>
                <Select
                  size="xs"
                  w={200}
                  disabled={!canEdit}
                  data={parentTableOptions}
                  value={drivingParentKey}
                  onChange={(v) => onUpdateTableConfig({ parentTable: v || undefined })}
                />
                <Text size="xs" c="dimmed">
                  · Condition dropdowns include columns from all {parentSources.length} parent tables!
                </Text>
              </>
            ) : (
              <Text size="xs" c="dimmed">
                Linked parent table:{' '}
                <Code>{drivingParentDef ? formatSqlTableName(drivingParentDef.id) : parentTableOptions[0]}</Code>
              </Text>
            )}
          </Group>
          <Group gap="xs" wrap="wrap">
            {workspace && (
              <Button
                size="compact-xs"
                variant="light"
                color="indigo"
                leftSection={<Eye size={12} />}
                loading={rulePreviewLoading}
                onClick={runRulePreview}
              >
                Test &amp; Preview Rows
              </Button>
            )}
            {canEdit && onAddInvariant && (
              <Switch
                size="xs"
                checked={autoVerify}
                onChange={(e) => setAutoVerify(e.currentTarget.checked)}
                label="Auto-verify new rules in Quality Report"
              />
            )}
          </Group>
        </Group>
      )}

      {/* Inline Live Rule Preview (runs against current unsaved draft config!) */}
      {rulePreviewError && (
        <Alert color="red" variant="light" withCloseButton onClose={() => setRulePreviewError(null)} py={8}>
          <Text size="xs">{rulePreviewError}</Text>
        </Alert>
      )}
      {rulePreview && (
        <Card withBorder p="xs" radius="sm" bg="var(--mantine-color-body)">
          <Stack gap={6}>
            <Group justify="space-between" wrap="wrap" gap="xs">
              <Group gap="xs">
                <Badge size="xs" color="teal" variant="light">
                  Live Rule Preview ({rulePreview.rows.length} rows)
                </Badge>
                <Text size="xs" c="dimmed">
                  Generated live from your current draft rules for <Code>{table.id.name}</Code>
                </Text>
              </Group>
              <Group gap={4}>
                <Button
                  size="compact-xs"
                  variant="subtle"
                  leftSection={<RefreshCw size={11} />}
                  loading={rulePreviewLoading}
                  onClick={runRulePreview}
                >
                  Refresh
                </Button>
                <ActionIcon size="xs" variant="subtle" color="gray" onClick={() => setRulePreview(null)} aria-label="Close preview">
                  <X size={12} />
                </ActionIcon>
              </Group>
            </Group>
            {rulePreview.rows.length === 0 ? (
              <Text size="xs" c="dimmed" fs="italic">
                0 rows generated in this sample (for example, if all sampled parents matched a 0-row rule).
              </Text>
            ) : (
              <ScrollArea mah={220}>
                <Table striped withTableBorder fz="11px" verticalSpacing={4}>
                  <Table.Thead>
                    <Table.Tr>
                      {rulePreview.columns.map((c) => (
                        <Table.Th key={c} ff="monospace">{c}</Table.Th>
                      ))}
                    </Table.Tr>
                  </Table.Thead>
                  <Table.Tbody>
                    {rulePreview.rows.map((row, rIdx) => (
                      <Table.Tr key={rIdx}>
                        {rulePreview.columns.map((c) => (
                          <Table.Td key={c} ff="monospace">
                            {row[c] == null ? (
                              <Text span c="dimmed" fs="italic">NULL</Text>
                            ) : (
                              String(row[c])
                            )}
                          </Table.Td>
                        ))}
                      </Table.Tr>
                    ))}
                  </Table.Tbody>
                </Table>
              </ScrollArea>
            )}
          </Stack>
        </Card>
      )}

      <Accordion variant="separated" multiple value={openPanels} onChange={setOpenPanels}>
        {hasParentFks && (
          <>
            {/* 1. Conditional Child Counts */}
            <Accordion.Item value="cardinality">
              <Accordion.Control icon={<GitBranch size={16} />}>
                <Group gap="xs">
                  <Text fw={600} size="sm">{RULE_GUIDE_META.cardinality.title}</Text>
                  <RuleExamplePopover ruleId="cardinality" />
                  {pcrRules.length > 0 && <Badge size="xs" color="indigo">{pcrRules.length}</Badge>}
                </Group>
              </Accordion.Control>
              <Accordion.Panel>
                <Stack gap="sm">
                  <Text size="xs" c="dimmed">
                    Generate different numbers of rows in <strong>{table.id.name}</strong> depending on parent column values.
                    Unmatched parents receive 0 rows (ideal for subtype tables).
                  </Text>
                  {pcrRules.length > 0 && (
                    <Table withTableBorder fz="xs">
                      <Table.Thead>
                        <Table.Tr>
                          <Table.Th>Rule</Table.Th>
                          <Table.Th>When Parent Matches</Table.Th>
                          <Table.Th>Rows / Parent</Table.Th>
                          <Table.Th>Overrides</Table.Th>
                          {canEdit && <Table.Th w={72} />}
                        </Table.Tr>
                      </Table.Thead>
                      <Table.Tbody>
                        {pcrRules.map((r, i) => (
                          <Table.Tr key={i} bg={editingPcrIdx === i ? 'var(--mantine-color-indigo-light)' : undefined}>
                            <Table.Td fw={500}>{r.name || `Rule ${i + 1}`}</Table.Td>
                            <Table.Td>{formatSpelToPlainEnglish(r.when)}</Table.Td>
                            <Table.Td fw={600}>
                              {r.minPerParent}–{r.maxPerParent}
                              {r.cardinalityDistribution && r.cardinalityDistribution !== 'UNIFORM' && (
                                <Badge size="xs" ml={6} variant="light" color="indigo">
                                  {r.cardinalityDistribution === 'NEGATIVE_BINOMIAL' ? 'Neg.Bin.' : 'Poisson'}
                                </Badge>
                              )}
                            </Table.Td>
                            <Table.Td>
                              {r.columnOverrides
                                ? Object.entries(r.columnOverrides).map(([k, v]) => `${k}=${v.constantValue ?? v.type}`).join(', ')
                                : '—'}
                            </Table.Td>
                            {canEdit && (
                              <Table.Td>
                                <Group gap={4} wrap="nowrap">
                                  <Tooltip label="Edit rule">
                                    <ActionIcon size="xs" color="indigo" variant="subtle" onClick={() => startEditPcr(i)}>
                                      <Pencil size={12} />
                                    </ActionIcon>
                                  </Tooltip>
                                  <Tooltip label="Delete rule">
                                    <ActionIcon className="sdg-danger-hover" size="xs" color="gray" variant="subtle" onClick={() => {
                                      const prev = pcrRules;
                                      onUpdateTableConfig({ parentCardinalityRules: pcrRules.filter((_, idx) => idx !== i) });
                                      if (editingPcrIdx === i) resetPcrForm();
                                      showUndoDeleteNotification(`Removed "${r.name || `Rule ${i + 1}`}"`, { parentCardinalityRules: prev });
                                    }}>
                                      <Trash2 size={12} />
                                    </ActionIcon>
                                  </Tooltip>
                                </Group>
                              </Table.Td>
                            )}
                          </Table.Tr>
                        ))}
                      </Table.Tbody>
                    </Table>
                  )}
                  {canEdit && (
                    <Card withBorder p="xs" radius="sm">
                      <Stack gap="xs">
                        <Group justify="space-between">
                          <Text size="xs" fw={600} c={editingPcrIdx != null ? 'indigo' : 'dimmed'}>
                            {editingPcrIdx != null ? `Editing Rule #${editingPcrIdx + 1}` : 'Add Conditional Count Rule'}
                          </Text>
                          {editingPcrIdx != null && (
                            <Button size="compact-xs" variant="light" color="red" leftSection={<X size={11} />} onClick={resetPcrForm}>
                              Cancel Edit
                            </Button>
                          )}
                        </Group>
                        <VisualConditionBuilder
                          variable="parent"
                          columns={parentColumnOptions}
                          parentSources={parentSources}
                          value={pcrWhen}
                          onChange={setPcrWhen}
                          label="When parent row matches"
                        />
                        <SimpleGrid cols={{ base: 1, sm: 5 }} spacing="xs" style={{ alignItems: 'end' }}>
                          <TextInput size="xs" label="Rule Name" placeholder="Enterprise tier seats" value={pcrName} onChange={(e) => setPcrName(e.currentTarget.value)} />
                          <NumberInput size="xs" label="Min Rows / Parent" min={0} value={pcrMin} onChange={setPcrMin} />
                          <NumberInput size="xs" label="Max Rows / Parent" min={0} value={pcrMax} onChange={setPcrMax} />
                          <Select
                            size="xs"
                            label={
                              <Group gap={4} display="inline-flex" wrap="nowrap">
                                <span>Count Curve</span>
                                <RuleExamplePopover ruleId="count-curve" />
                              </Group>
                            }
                            data={[
                              { value: 'UNIFORM', label: 'Flat' },
                              { value: 'POISSON', label: 'Poisson' },
                              { value: 'NEGATIVE_BINOMIAL', label: 'Spiky (Neg. Bin.)' },
                            ]}
                            value={pcrDist}
                            onChange={(v) => setPcrDist(v ?? 'UNIFORM')}
                          />
                          <Select size="xs" label="Optional Fixed Column" clearable data={columnOptions} value={pcrOvCol} onChange={setPcrOvCol} />
                        </SimpleGrid>
                        {pcrDist !== 'UNIFORM' && (
                          <SimpleGrid cols={{ base: 1, sm: pcrDist === 'NEGATIVE_BINOMIAL' ? 2 : 1 }} spacing="xs">
                            <NumberInput size="xs" label="Average Rows / Parent (opt)" placeholder="Auto" min={0.1} step={0.5} value={pcrMean} onChange={setPcrMean} />
                            {pcrDist === 'NEGATIVE_BINOMIAL' && (
                              <NumberInput size="xs" label="Spikiness r (opt, smaller = spikier)" placeholder="1.0" min={0.1} step={0.25} value={pcrDisp} onChange={setPcrDisp} />
                            )}
                          </SimpleGrid>
                        )}
                        <Group justify="space-between" align="flex-end">
                          {pcrOvCol ? (
                            <TextInput size="xs" label={`Set ${pcrOvCol} =`} placeholder="e.g. COLLABORATOR" value={pcrOvVal} onChange={(e) => setPcrOvVal(e.currentTarget.value)} style={{ flex: 1 }} />
                          ) : <div />}
                          <Button size="xs" leftSection={editingPcrIdx != null ? <Check size={13} /> : <Plus size={13} />} onClick={saveCardinalityRule}>
                            {editingPcrIdx != null ? 'Update Rule' : 'Add Rule'}
                          </Button>
                        </Group>
                      </Stack>
                    </Card>
                  )}
                </Stack>
              </Accordion.Panel>
            </Accordion.Item>

            {/* 2. Ordered Lifecycle / Event Steps */}
            <Accordion.Item value="lifecycle">
              <Accordion.Control icon={<Workflow size={16} />}>
                <Group gap="xs">
                  <Text fw={600} size="sm">{RULE_GUIDE_META.lifecycle.title}</Text>
                  <RuleExamplePopover ruleId="lifecycle" />
                  {(lifecycle?.steps?.length ?? 0) > 0 && (
                    <Badge size="xs" variant="light" color="indigo">{lifecycle!.steps.length} steps</Badge>
                  )}
                </Group>
              </Accordion.Control>
              <Accordion.Panel>
                <Stack gap="sm">
                  {/* Top: Lifecycle Chain Settings in its own clear bordered card */}
                  <Card withBorder p="xs" radius="sm">
                    <Stack gap="xs">
                      <Group justify="space-between">
                        <Text size="xs" fw={600} c="dimmed">1. Lifecycle Timeline Settings</Text>
                        {canEdit && lifecycle && (
                          <Popover
                            opened={confirmRemoveLifecycle}
                            onChange={setConfirmRemoveLifecycle}
                            position="bottom-end"
                            withArrow
                            shadow="md"
                          >
                            <Popover.Target>
                              <Button
                                size="compact-xs"
                                variant="light"
                                color="red"
                                leftSection={<Trash2 size={11} />}
                                onClick={() => setConfirmRemoveLifecycle(true)}
                              >
                                Remove Entire Lifecycle
                              </Button>
                            </Popover.Target>
                            <Popover.Dropdown p="xs">
                              <Stack gap={6}>
                                <Text size="xs" fw={600}>
                                  Remove all {lifecycle.steps.length} lifecycle step{lifecycle.steps.length === 1 ? '' : 's'}?
                                </Text>
                                <Group justify="flex-end" gap={6}>
                                  <Button size="compact-xs" variant="default" onClick={() => setConfirmRemoveLifecycle(false)}>
                                    Cancel
                                  </Button>
                                  <Button
                                    size="compact-xs"
                                    color="red"
                                    onClick={() => {
                                      const prev = lifecycle;
                                      setConfirmRemoveLifecycle(false);
                                      onUpdateTableConfig({ lifecycleChain: undefined });
                                      showUndoDeleteNotification(
                                        `Removed Ordered Lifecycle (${prev.steps.length} steps)`,
                                        { lifecycleChain: prev }
                                      );
                                    }}
                                  >
                                    Delete All
                                  </Button>
                                </Group>
                              </Stack>
                            </Popover.Dropdown>
                          </Popover>
                        )}
                      </Group>
                      <SimpleGrid cols={{ base: 1, sm: 2 }} spacing="xs">
                        <Select
                          size="xs"
                          label="Parent Table"
                          disabled={!canEdit}
                          data={parentTableOptions}
                          value={lifecycle?.parentTable || drivingParentKey}
                          onChange={(v) => updateLifecycle({ parentTable: v || undefined })}
                        />
                        <Select
                          size="xs"
                          label="Sequence # Column"
                          clearable
                          disabled={!canEdit}
                          data={columnOptions}
                          value={lifecycle?.sequenceColumn ?? null}
                          onChange={(v) => updateLifecycle({ sequenceColumn: v || undefined })}
                        />
                        <Select
                          size="xs"
                          label="Increasing Event Date Column"
                          clearable
                          disabled={!canEdit}
                          data={dateColumnOptions}
                          value={lifecycle?.dateColumn ?? null}
                          onChange={(v) => updateLifecycle({ dateColumn: v || undefined })}
                        />
                        <Select
                          size="xs"
                          label="Start Event Dates From"
                          description="Step 1 begins on or after this date"
                          disabled={!canEdit}
                          data={anchorDropdownData}
                          value={anchorDropdownValue}
                          placeholder={lifecycle?.anchorDateExpression || 'Pick parent date column'}
                          onChange={(v) => {
                            if (!v || v === '__NONE__') {
                              updateLifecycle({ anchorDateExpression: undefined });
                            } else if (v.startsWith('col::')) {
                              updateLifecycle({ anchorDateExpression: `#parent['${v.slice(5)}']` });
                            }
                          }}
                        />
                      </SimpleGrid>
                      <Switch
                        size="xs"
                        label="Snap lifecycle dates to business days (Mon–Fri)"
                        disabled={!canEdit}
                        checked={Boolean(lifecycle?.businessDaysOnly)}
                        onChange={(e) => updateLifecycle({ businessDaysOnly: e.currentTarget.checked })}
                      />
                    </Stack>
                  </Card>

                  {/* Middle: Ordered Steps Table with Up/Down, Edit, Delete */}
                  <div>
                    <Text size="xs" fw={600} c="dimmed" mb={6}>
                      2. Ordered Steps (Executed Top-to-Bottom per Parent)
                    </Text>
                    {(lifecycle?.steps?.length ?? 0) === 0 ? (
                      <Text size="xs" c="dimmed" fs="italic">
                        No steps defined yet. Add Step 1 below (e.g. CREATED).
                      </Text>
                    ) : (
                      <Table withTableBorder fz="xs">
                        <Table.Thead>
                          <Table.Tr>
                            <Table.Th>Order &amp; Step</Table.Th>
                            <Table.Th>Only When</Table.Th>
                            <Table.Th>Count</Table.Th>
                            <Table.Th>Day Gap</Table.Th>
                            <Table.Th>Column Values</Table.Th>
                            {canEdit && <Table.Th w={116} />}
                          </Table.Tr>
                        </Table.Thead>
                        <Table.Tbody>
                          {lifecycle!.steps.map((s, idx) => (
                            <Table.Tr key={idx} bg={editingStepIdx === idx ? 'var(--mantine-color-indigo-light)' : undefined}>
                              <Table.Td fw={600}>
                                <Badge size="xs" variant="light" color="indigo" mr={6}>{idx + 1}</Badge>
                                {s.name || `Step ${idx + 1}`}
                              </Table.Td>
                              <Table.Td>{formatSpelToPlainEnglish(s.when)}</Table.Td>
                              <Table.Td>
                                {s.minCount}–{s.maxCount}
                                {s.probability != null ? ` (${Math.round(s.probability * 100)}%)` : ''}
                              </Table.Td>
                              <Table.Td>+{s.dayGapMin ?? 0}..{s.dayGapMax ?? 30}d</Table.Td>
                              <Table.Td>
                                {s.columnOverrides
                                  ? Object.entries(s.columnOverrides).map(([k, v]) => `${k}=${v.constantValue ?? v.type}`).join(', ')
                                  : '—'}
                              </Table.Td>
                              {canEdit && (
                                <Table.Td>
                                  <Group gap={2} wrap="nowrap">
                                    <Tooltip label="Move step up">
                                      <ActionIcon size="xs" variant="subtle" color="gray" disabled={idx === 0} onClick={() => moveLifecycleStep(idx, -1)}>
                                        <ArrowUp size={11} />
                                      </ActionIcon>
                                    </Tooltip>
                                    <Tooltip label="Move step down">
                                      <ActionIcon size="xs" variant="subtle" color="gray" disabled={idx === lifecycle!.steps.length - 1} onClick={() => moveLifecycleStep(idx, 1)}>
                                        <ArrowDown size={11} />
                                      </ActionIcon>
                                    </Tooltip>
                                    <Tooltip label="Edit step">
                                      <ActionIcon size="xs" variant="subtle" color="indigo" onClick={() => startEditStep(idx)}>
                                        <Pencil size={11} />
                                      </ActionIcon>
                                    </Tooltip>
                                    <Tooltip label="Delete step">
                                      <ActionIcon className="sdg-danger-hover" size="xs" variant="subtle" color="gray" onClick={() => removeLifecycleStep(idx)}>
                                        <Trash2 size={11} />
                                      </ActionIcon>
                                    </Tooltip>
                                  </Group>
                                </Table.Td>
                              )}
                            </Table.Tr>
                          ))}
                        </Table.Tbody>
                      </Table>
                    )}
                  </div>

                  {/* Bottom: Add / Edit Step Form */}
                  {canEdit && (
                    <Card withBorder p="xs" radius="sm">
                      <Stack gap="xs">
                        <Group justify="space-between">
                          <Text size="xs" fw={600} c={editingStepIdx != null ? 'teal' : 'dimmed'}>
                            {editingStepIdx != null ? `Editing Step #${editingStepIdx + 1}` : '3. Add a New Lifecycle Step'}
                          </Text>
                          {editingStepIdx != null && (
                            <Button size="compact-xs" variant="light" color="red" leftSection={<X size={11} />} onClick={resetStepForm}>
                              Cancel Edit
                            </Button>
                          )}
                        </Group>
                        <VisualConditionBuilder
                          variable="parent"
                          columns={parentColumnOptions}
                          parentSources={parentSources}
                          value={stepWhen}
                          onChange={setStepWhen}
                          label="Optional parent condition (leave blank to run for every parent)"
                          placeholderValue="e.g. CHURNED"
                        />
                        <SimpleGrid cols={{ base: 1, sm: 6 }} spacing="xs" style={{ alignItems: 'end' }}>
                          <TextInput size="xs" label="Step Name" placeholder="Account Created" value={stepName} onChange={(e) => setStepName(e.currentTarget.value)} />
                          <NumberInput size="xs" label="Min Count" min={0} value={stepMin} onChange={setStepMin} />
                          <NumberInput size="xs" label="Max Count" min={0} value={stepMax} onChange={setStepMax} />
                          <NumberInput size="xs" label="Min Days After Prev" min={0} value={stepGapMin} onChange={setStepGapMin} />
                          <NumberInput size="xs" label="Max Days After Prev" min={0} value={stepGapMax} onChange={setStepGapMax} />
                          <Select
                            size="xs"
                            label={
                              <Group gap={4} display="inline-flex" wrap="nowrap">
                                <span>Gap Curve</span>
                                <RuleExamplePopover ruleId="date-lag-curve" />
                              </Group>
                            }
                            data={DAY_GAP_CURVE_OPTIONS}
                            value={stepGapDist}
                            onChange={(v) => setStepGapDist(v ?? 'UNIFORM')}
                          />
                        </SimpleGrid>
                        <Group align="flex-end" gap="xs">
                          <NumberInput size="xs" label="Chance to Occur (%, opt)" placeholder="100" w={160} min={0} max={100} suffix="%" value={stepProb} onChange={setStepProb} />
                          <Select size="xs" label="Set Column" clearable data={columnOptions} value={stepOvCol} onChange={setStepOvCol} style={{ flex: 1 }} />
                          <TextInput size="xs" label="To Value" placeholder="CREATED" value={stepOvVal} onChange={(e) => setStepOvVal(e.currentTarget.value)} style={{ flex: 1 }} />
                          <Button size="xs" color={editingStepIdx != null ? 'teal' : undefined} leftSection={editingStepIdx != null ? <Check size={13} /> : <Plus size={13} />} onClick={saveLifecycleStep}>
                            {editingStepIdx != null ? 'Update Step' : 'Add Step'}
                          </Button>
                        </Group>
                      </Stack>
                    </Card>
                  )}
                </Stack>
              </Accordion.Panel>
            </Accordion.Item>

            {/* 2b. Branching State Machine (Weighted Markov Lifecycle) */}
            <Accordion.Item value="state-machine">
              <Accordion.Control icon={<GitFork size={16} />}>
                <Group gap="xs">
                  <Text fw={600} size="sm">{RULE_GUIDE_META['state-machine'].title}</Text>
                  <RuleExamplePopover ruleId="state-machine" />
                  {(stateMachine?.states?.length ?? 0) > 0 && (
                    <Badge size="xs" color="gray">{stateMachine!.states.length} statuses</Badge>
                  )}
                </Group>
              </Accordion.Control>
              <Accordion.Panel>
                <Stack gap="sm">
                  <Text size="xs" c="dimmed">
                    Generate realistic branching workflows per parent with weighted transitions, optional parent guards, and safe retry loops
                    (e.g. <code>SUBMITTED → IN_REVIEW → APPROVED / REJECTED → APPEALED → IN_REVIEW</code>).
                  </Text>

                  <Card withBorder p="xs" radius="sm">
                    <Stack gap="xs">
                      <Group justify="space-between">
                        <Text size="xs" fw={600} c="dimmed">1. State Machine Settings</Text>
                        {canEdit && (stateMachine?.states?.length ?? 0) > 0 && (
                          <Popover
                            opened={confirmRemoveStateMachine}
                            onChange={setConfirmRemoveStateMachine}
                            position="bottom-end"
                            withArrow
                            shadow="md"
                          >
                            <Popover.Target>
                              <Button
                                size="compact-xs"
                                variant="light"
                                color="red"
                                leftSection={<Trash2 size={11} />}
                                onClick={() => setConfirmRemoveStateMachine(true)}
                              >
                                Remove State Machine
                              </Button>
                            </Popover.Target>
                            <Popover.Dropdown p="xs">
                              <Stack gap={6}>
                                <Text size="xs" fw={600}>
                                  Remove all {stateMachine!.states.length} states from {table.id.name}?
                                </Text>
                                <Group justify="flex-end" gap={6}>
                                  <Button size="compact-xs" variant="default" onClick={() => setConfirmRemoveStateMachine(false)}>
                                    Cancel
                                  </Button>
                                  <Button
                                    size="compact-xs"
                                    color="red"
                                    onClick={() => {
                                      const prev = stateMachine;
                                      setConfirmRemoveStateMachine(false);
                                      onUpdateTableConfig({ stateMachine: undefined });
                                      resetSmStateForm();
                                      showUndoDeleteNotification(
                                        `Removed State Machine (${prev?.states.length ?? 0} states)`,
                                        { stateMachine: prev }
                                      );
                                    }}
                                  >
                                    Remove
                                  </Button>
                                </Group>
                              </Stack>
                            </Popover.Dropdown>
                          </Popover>
                        )}
                      </Group>
                      <SimpleGrid cols={{ base: 1, sm: 2 }} spacing="xs">
                        <Select
                          size="xs"
                          label="Parent Table"
                          disabled={!canEdit}
                          data={parentTableOptions}
                          value={stateMachine?.parentTable ?? drivingParentKey}
                          onChange={(v) => updateStateMachine({ parentTable: v || undefined })}
                        />
                        <Select
                          size="xs"
                          label="State / Status Column"
                          disabled={!canEdit}
                          data={columnOptions}
                          value={stateMachine?.stateColumn ?? null}
                          onChange={(v) => updateStateMachine({ stateColumn: v || '' })}
                        />
                        <Select
                          size="xs"
                          label="Sequence # Column (opt)"
                          clearable
                          disabled={!canEdit}
                          data={columnOptions}
                          value={stateMachine?.sequenceColumn ?? null}
                          onChange={(v) => updateStateMachine({ sequenceColumn: v || undefined })}
                        />
                        <Select
                          size="xs"
                          label="Event Date Column (opt)"
                          clearable
                          disabled={!canEdit}
                          data={dateColumnOptions}
                          value={stateMachine?.dateColumn ?? null}
                          onChange={(v) => updateStateMachine({ dateColumn: v || undefined })}
                        />
                      </SimpleGrid>
                      <SimpleGrid cols={{ base: 1, sm: 2 }} spacing="xs">
                        <Select
                          size="xs"
                          label="Starting Status"
                          disabled={!canEdit}
                          data={(stateMachine?.states ?? []).map((s) => s.name)}
                          placeholder="Add statuses below first"
                          value={stateMachine?.initialState || null}
                          onChange={(v) => updateStateMachine({ initialState: v || '' })}
                        />
                        <Select
                          size="xs"
                          label="Start Dates From"
                          disabled={!canEdit}
                          data={anchorDropdownData}
                          value={
                            parseAnchorParentCol(stateMachine?.anchorDateExpression)
                              ? `col::${parseAnchorParentCol(stateMachine?.anchorDateExpression)}`
                              : !stateMachine?.anchorDateExpression
                                ? '__NONE__'
                                : null
                          }
                          onChange={(v) => {
                            if (!v || v === '__NONE__') updateStateMachine({ anchorDateExpression: undefined });
                            else if (v.startsWith('col::')) updateStateMachine({ anchorDateExpression: `#parent['${v.slice(5)}']` });
                          }}
                        />
                        <NumberInput
                          size="xs"
                          label="Max Events per Parent"
                          min={1}
                          max={100}
                          disabled={!canEdit}
                          value={stateMachine?.maxTransitions ?? 12}
                          onChange={(v) => updateStateMachine({ maxTransitions: Math.max(1, Number(v) || 12) })}
                        />
                        <NumberInput
                          size="xs"
                          label="Max Repeats per Status"
                          min={1}
                          max={20}
                          disabled={!canEdit}
                          value={stateMachine?.maxVisitsPerState ?? 2}
                          onChange={(v) => updateStateMachine({ maxVisitsPerState: Math.max(1, Number(v) || 2) })}
                        />
                      </SimpleGrid>
                      <Switch
                        size="xs"
                        label="Snap event dates to business days (Mon–Fri)"
                        disabled={!canEdit}
                        checked={Boolean(stateMachine?.businessDaysOnly)}
                        onChange={(e) => updateStateMachine({ businessDaysOnly: e.currentTarget.checked })}
                      />
                    </Stack>
                  </Card>

                  <div>
                    <Text size="xs" fw={600} c="dimmed" mb={6}>
                      2. States &amp; Weighted Transitions
                    </Text>
                    {(stateMachine?.states?.length ?? 0) === 0 ? (
                      <Text size="xs" c="dimmed" fs="italic">
                        No states defined yet. Add your initial state below (e.g. SUBMITTED).
                      </Text>
                    ) : (
                      <Table withTableBorder fz="xs">
                        <Table.Thead>
                          <Table.Tr>
                            <Table.Th>State</Table.Th>
                            <Table.Th>Day Gap</Table.Th>
                            <Table.Th>Next Transitions (Weighted)</Table.Th>
                            {canEdit && <Table.Th w={72} />}
                          </Table.Tr>
                        </Table.Thead>
                        <Table.Tbody>
                          {stateMachine!.states.map((st, idx) => (
                            <Table.Tr key={idx} bg={editingSmStateIdx === idx ? 'var(--mantine-color-gray-light)' : undefined}>
                              <Table.Td fw={600}>
                                <Group gap={6}>
                                  <Text size="xs" fw={600}>{st.name}</Text>
                                  {st.name === stateMachine!.initialState && (
                                    <Badge size="xs" color="indigo" variant="light">Start</Badge>
                                  )}
                                  {st.terminal && (
                                    <Badge size="xs" color="gray" variant="light">Terminal</Badge>
                                  )}
                                </Group>
                              </Table.Td>
                              <Table.Td>+{st.dayGapMin ?? 0}..{st.dayGapMax ?? 0}d</Table.Td>
                              <Table.Td>
                                {st.terminal || !(st.transitions?.length) ? (
                                  <Text size="xs" c="dimmed" fs="italic">Ends walk</Text>
                                ) : (
                                  <Group gap={4} wrap="wrap">
                                    {st.transitions.map((tr, ti) => (
                                      <Badge key={ti} size="xs" variant="light" color="gray">
                                        → {tr.to} ({tr.weight ?? 1}){tr.when ? ` if ${formatSpelToPlainEnglish(tr.when)}` : ''}
                                      </Badge>
                                    ))}
                                  </Group>
                                )}
                              </Table.Td>
                              {canEdit && (
                                <Table.Td>
                                  <Group gap={2} wrap="nowrap">
                                    <Tooltip label="Edit state">
                                      <ActionIcon size="xs" variant="subtle" color="gray" onClick={() => startEditSmState(idx)}>
                                        <Pencil size={11} />
                                      </ActionIcon>
                                    </Tooltip>
                                    <Tooltip label="Delete state">
                                      <ActionIcon className="sdg-danger-hover" size="xs" variant="subtle" color="gray" onClick={() => removeSmState(idx)}>
                                        <Trash2 size={11} />
                                      </ActionIcon>
                                    </Tooltip>
                                  </Group>
                                </Table.Td>
                              )}
                            </Table.Tr>
                          ))}
                        </Table.Tbody>
                      </Table>
                    )}
                  </div>

                  {canEdit && (
                    <Card withBorder p="xs" radius="sm">
                      <Stack gap="xs">
                        <Group justify="space-between">
                          <Text size="xs" fw={600} c={editingSmStateIdx != null ? 'lime.8' : 'dimmed'}>
                            {editingSmStateIdx != null ? `Editing State "${smStateName}"` : '3. Add a State & Outgoing Transitions'}
                          </Text>
                          {editingSmStateIdx != null && (
                            <Button size="compact-xs" variant="light" color="red" leftSection={<X size={11} />} onClick={resetSmStateForm}>
                              Cancel Edit
                            </Button>
                          )}
                        </Group>
                        <SimpleGrid cols={{ base: 1, sm: 5 }} spacing="xs" style={{ alignItems: 'end' }}>
                          <TextInput size="xs" label="State Name" placeholder="IN_REVIEW" value={smStateName} onChange={(e) => setSmStateName(e.currentTarget.value)} />
                          <NumberInput size="xs" label="Min Days After Prev" min={0} value={smGapMin} onChange={setSmGapMin} />
                          <NumberInput size="xs" label="Max Days After Prev" min={0} value={smGapMax} onChange={setSmGapMax} />
                          <Select
                            size="xs"
                            label={
                              <Group gap={4} display="inline-flex" wrap="nowrap">
                                <span>Gap Curve</span>
                                <RuleExamplePopover ruleId="date-lag-curve" />
                              </Group>
                            }
                            data={DAY_GAP_CURVE_OPTIONS}
                            value={smGapDist}
                            onChange={(v) => setSmGapDist(v ?? 'UNIFORM')}
                          />
                          <Switch size="xs" label="Terminal (End State)" mb={6} checked={smTerminal} onChange={(e) => setSmTerminal(e.currentTarget.checked)} />
                        </SimpleGrid>

                        {!smTerminal && (
                          <Stack gap={6} p="xs" style={{ border: '1px dashed var(--mantine-color-default-border)', borderRadius: 6 }}>
                            <Text size="xs" fw={600} c="dimmed">Outgoing Transitions from {smStateName || 'this state'}</Text>
                            {smTransitions.length > 0 && (
                              <Group gap={6} wrap="wrap">
                                {smTransitions.map((tr, ti) => (
                                  <Badge
                                    key={ti}
                                    size="sm"
                                    variant="light"
                                    color="gray"
                                    rightSection={
                                      <ActionIcon size={14} variant="transparent" color="red" onClick={() => setSmTransitions((prev) => prev.filter((_, i) => i !== ti))}>
                                        <X size={10} />
                                      </ActionIcon>
                                    }
                                  >
                                    → {tr.to} (wt {tr.weight ?? 1}){tr.when ? ` when ${formatSpelToPlainEnglish(tr.when)}` : ''}
                                  </Badge>
                                ))}
                              </Group>
                            )}
                            <Group align="flex-end" gap="xs" wrap="wrap">
                              <TextInput size="xs" label="Target State" placeholder="APPROVED" w={160} value={smTrTo} onChange={(e) => setSmTrTo(e.currentTarget.value)} />
                              <NumberInput size="xs" label="Weight" min={1} w={90} value={smTrWeight} onChange={setSmTrWeight} />
                              <Button size="xs" variant="light" color="gray" leftSection={<Plus size={12} />} disabled={!smTrTo.trim()} onClick={addDraftTransition}>
                                Add Branch
                              </Button>
                            </Group>
                            <VisualConditionBuilder
                              variable="parent"
                              columns={parentColumnOptions}
                              parentSources={parentSources}
                              value={smTrWhen}
                              onChange={setSmTrWhen}
                              label="Optional guard condition for this branch (leave blank for always eligible)"
                              placeholderValue="e.g. 10000"
                            />
                          </Stack>
                        )}

                        <Group justify="flex-end">
                          <Button
                            size="xs"
                            color={editingSmStateIdx != null ? 'gray' : undefined}
                            leftSection={editingSmStateIdx != null ? <Check size={13} /> : <Plus size={13} />}
                            disabled={!smStateName.trim()}
                            onClick={saveSmState}
                          >
                            {editingSmStateIdx != null ? 'Update State' : 'Add State'}
                          </Button>
                        </Group>
                      </Stack>
                    </Card>
                  )}
                </Stack>
              </Accordion.Panel>
            </Accordion.Item>

            {/* 3. Exact Total Splits */}
            <Accordion.Item value="splits">
              <Accordion.Control icon={<Percent size={16} />}>
                <Group gap="xs">
                  <Text fw={600} size="sm">{RULE_GUIDE_META.splits.title}</Text>
                  <RuleExamplePopover ruleId="splits" />
                  {siblingSplits.length > 0 && <Badge size="xs" color="gray">{siblingSplits.length}</Badge>}
                </Group>
              </Accordion.Control>
              <Accordion.Panel>
                <Stack gap="sm">
                  <Text size="xs" c="dimmed">
                    Make all sibling rows for a parent add up to an exact total (e.g. <Code>100.00</Code> or a parent column), or balance <Code>DEBIT == CREDIT</Code> ledger entries.
                  </Text>
                  {siblingSplits.length > 0 && (
                    <Table withTableBorder fz="xs">
                      <Table.Thead>
                        <Table.Tr>
                          <Table.Th>Name</Table.Th>
                          <Table.Th>Mode</Table.Th>
                          <Table.Th>Column</Table.Th>
                          <Table.Th>Target Total</Table.Th>
                          {canEdit && <Table.Th w={72} />}
                        </Table.Tr>
                      </Table.Thead>
                      <Table.Tbody>
                        {siblingSplits.map((s, i) => (
                          <Table.Tr key={i} bg={editingSplitIdx === i ? 'var(--mantine-color-gray-light)' : undefined}>
                            <Table.Td fw={500}>{s.name || `Split ${i + 1}`}</Table.Td>
                            <Table.Td>
                              <Badge size="xs" variant="light">
                                {s.mode === 'BALANCED_PAIRS' ? 'Debits = Credits' : 'Exact Total'}
                              </Badge>
                            </Table.Td>
                            <Table.Td><Code>{s.column}</Code></Table.Td>
                            <Table.Td>{s.targetTotalExpression ? formatSpelToPlainEnglish(s.targetTotalExpression) : (s.targetTotal ?? 'Auto balanced')}</Table.Td>
                            {canEdit && (
                              <Table.Td>
                                <Group gap={4} wrap="nowrap">
                                  <Tooltip label="Edit split">
                                    <ActionIcon size="xs" color="gray" variant="subtle" onClick={() => startEditSplit(i)}>
                                      <Pencil size={12} />
                                    </ActionIcon>
                                  </Tooltip>
                                  <Tooltip label="Delete split">
                                    <ActionIcon className="sdg-danger-hover" size="xs" color="gray" variant="subtle" onClick={() => {
                                      const prev = siblingSplits;
                                      onUpdateTableConfig({ siblingSplits: siblingSplits.filter((_, idx) => idx !== i) });
                                      if (editingSplitIdx === i) resetSplitForm();
                                      showUndoDeleteNotification(`Removed "${s.name || `Split ${i + 1}`}"`, { siblingSplits: prev });
                                    }}>
                                      <Trash2 size={12} />
                                    </ActionIcon>
                                  </Tooltip>
                                </Group>
                              </Table.Td>
                            )}
                          </Table.Tr>
                        ))}
                      </Table.Tbody>
                    </Table>
                  )}
                  {canEdit && (
                    <Card withBorder p="xs" radius="sm">
                      <Stack gap="xs">
                        <Group justify="space-between">
                          <Text size="xs" fw={600} c={editingSplitIdx != null ? 'gray' : 'dimmed'}>
                            {editingSplitIdx != null ? `Editing Split #${editingSplitIdx + 1}` : 'Add Exact Total Split'}
                          </Text>
                          {editingSplitIdx != null && (
                            <Button size="compact-xs" variant="light" color="red" leftSection={<X size={11} />} onClick={resetSplitForm}>
                              Cancel Edit
                            </Button>
                          )}
                        </Group>
                        <SimpleGrid cols={{ base: 1, sm: 2 }} spacing="xs">
                          <TextInput size="xs" label="Rule Name" placeholder="Cost-center 100% split" value={spName} onChange={(e) => setSpName(e.currentTarget.value)} />
                          <Select size="xs" label="Split Behavior" data={SPLIT_MODE_OPTIONS} value={spMode} onChange={(v) => setSpMode((v as 'PARTITION' | 'BALANCED_PAIRS') || 'PARTITION')} />
                          <Select size="xs" label="Numeric Column" data={numericColumnOptions} value={spCol} onChange={setSpCol} />
                          <NumberInput size="xs" label="Fixed Total" value={spTotal} onChange={setSpTotal} disabled={spMode === 'BALANCED_PAIRS' || Boolean(spTotalExpr.trim())} />
                        </SimpleGrid>
                        <SimpleGrid cols={{ base: 1, sm: 3 }} spacing="xs">
                          <Select
                            size="xs"
                            label="Match Parent Column Total (optional)"
                            disabled={spMode === 'BALANCED_PAIRS'}
                            data={splitParentDropdownData}
                            value={splitParentDropdownValue}
                            placeholder={spTotalExpr || 'Use Fixed Total Above'}
                            onChange={(v) => {
                              if (!v || v === '__FIXED__') setSpTotalExpr('');
                              else if (v.startsWith('col::')) setSpTotalExpr(`#parent['${v.slice(5)}']`);
                            }}
                          />
                          <NumberInput size="xs" label="Min Share per Row (opt)" min={0} value={spMinShare} onChange={setSpMinShare} />
                          {spMode === 'BALANCED_PAIRS' ? (
                            <Select size="xs" label="Debit / Credit Indicator Column" clearable data={columnOptions} value={spDcCol} onChange={setSpDcCol} />
                          ) : <div />}
                        </SimpleGrid>
                        <Group justify="flex-end">
                          <Button size="xs" leftSection={editingSplitIdx != null ? <Check size={13} /> : <Plus size={13} />} onClick={saveSiblingSplit} disabled={!spCol}>
                            {editingSplitIdx != null ? 'Update Split' : 'Add Split Rule'}
                          </Button>
                        </Group>
                      </Stack>
                    </Card>
                  )}
                </Stack>
              </Accordion.Panel>
            </Accordion.Item>
          </>
        )}

        {/* 3b. Same-Owner (Tenant-Scoped) Foreign Keys */}
        {(externalParentFks.length >= 2 || scopedFks.length > 0) && (
          <Accordion.Item value="scoped-fk">
            <Accordion.Control icon={<Link2 size={16} />}>
              <Group gap="xs">
                <Text fw={600} size="sm">{RULE_GUIDE_META['scoped-fk'].title}</Text>
                <RuleExamplePopover ruleId="scoped-fk" />
                {scopedFks.length > 0 && <Badge size="xs" color="gray">{scopedFks.length}</Badge>}
              </Group>
            </Accordion.Control>
            <Accordion.Panel>
              <Stack gap="xs">
                <Text size="xs" c="dimmed">
                  Prevent cross-tenant data leaks in diamond joins: require a foreign key (e.g. <code>bank_account_id</code>)
                  to only pick parent rows that share the same owner column (e.g. <code>org_id</code>) as this row.
                </Text>
                {scopedFks.map((sfk, i) => (
                  <Group
                    key={i}
                    justify="space-between"
                    p={8}
                    bg={editingSfkIdx === i ? 'var(--mantine-color-gray-light)' : undefined}
                    style={{ border: '1px solid var(--mantine-color-default-border)', borderRadius: 6 }}
                  >
                    <Group gap="xs" wrap="wrap">
                      <Badge size="xs" color="gray" variant="light">Same-Owner</Badge>
                      <Text size="xs" fw={600}>{sfk.name || sfk.fkColumns.join(', ')}</Text>
                      <Code>{sfk.fkColumns.join(', ')} → parent.{sfk.matchColumn} == {sfk.localColumn}</Code>
                      <Badge size="xs" color="gray" variant="outline">{sfk.fallbackPolicy ?? 'NULL_IF_NULLABLE'}</Badge>
                    </Group>
                    {canEdit && (
                      <Group gap={4}>
                        <Tooltip label="Edit rule">
                          <ActionIcon size="xs" color="gray" variant="subtle" onClick={() => startEditSfk(i)}>
                            <Pencil size={12} />
                          </ActionIcon>
                        </Tooltip>
                        <Tooltip label="Delete rule">
                          <ActionIcon className="sdg-danger-hover"
                            size="xs"
                            color="gray"
                            variant="subtle"
                            onClick={() => {
                              const prev = scopedFks;
                              onUpdateTableConfig({ scopedForeignKeys: scopedFks.filter((_, idx) => idx !== i) });
                              if (editingSfkIdx === i) resetSfkForm();
                              showUndoDeleteNotification(`Removed "${sfk.name || 'Scoped FK'}"`, { scopedForeignKeys: prev });
                            }}
                          >
                            <Trash2 size={12} />
                          </ActionIcon>
                        </Tooltip>
                      </Group>
                    )}
                  </Group>
                ))}
                {canEdit && (
                  <Card withBorder p="xs" radius="sm">
                    <Stack gap="xs">
                      {editingSfkIdx != null && (
                        <Group justify="space-between">
                          <Text size="xs" fw={600} c="gray">Editing Same-Owner FK #{editingSfkIdx + 1}</Text>
                          <Button size="compact-xs" variant="light" color="red" leftSection={<X size={11} />} onClick={resetSfkForm}>Cancel Edit</Button>
                        </Group>
                      )}
                      <SimpleGrid cols={{ base: 1, sm: 5 }} spacing="xs">
                        <TextInput size="xs" label="Rule Name" placeholder="Same-org bank account" value={sfkName} onChange={(e) => setSfkName(e.currentTarget.value)} />
                        <Select
                          size="xs"
                          label="Foreign Key Column to Restrict"
                          data={externalParentFks.map((fk) => ({
                            value: fk.sourceColumns[0],
                            label: `${fk.sourceColumns.join(', ')} → ${fk.targetTable.name}`,
                          }))}
                          value={sfkFkCol}
                          onChange={(v) => {
                            setSfkFkCol(v);
                            setSfkMatchCol(null);
                          }}
                        />
                        <Select
                          size="xs"
                          label="Owner Column on Target Table"
                          placeholder={sfkFkCol ? 'Pick parent column' : 'Pick FK first'}
                          data={scopedFkTargetCols}
                          value={sfkMatchCol}
                          onChange={setSfkMatchCol}
                          disabled={!sfkFkCol}
                        />
                        <Select
                          size="xs"
                          label="Matching Owner Column on This Table"
                          data={columnOptions}
                          value={sfkLocalCol}
                          onChange={setSfkLocalCol}
                        />
                        <Select
                          size="xs"
                          label="If Owner Has No Matching Record"
                          data={[
                            { value: 'NULL_IF_NULLABLE', label: 'Leave NULL (if nullable)' },
                            { value: 'ANY_PARENT', label: 'Fallback to any parent' },
                            { value: 'ERROR', label: 'Fail run strictly' },
                          ]}
                          value={sfkFallback}
                          onChange={(v) => setSfkFallback((v as ScopedFkFallbackPolicy) || 'NULL_IF_NULLABLE')}
                        />
                      </SimpleGrid>
                      <Group justify="flex-end">
                        <Button
                          size="xs"
                          color={editingSfkIdx != null ? 'gray' : undefined}
                          leftSection={editingSfkIdx != null ? <Check size={13} /> : <Plus size={13} />}
                          disabled={!sfkFkCol || !sfkMatchCol || !sfkLocalCol}
                          onClick={saveScopedFk}
                        >
                          {editingSfkIdx != null ? 'Update Same-Owner FK' : 'Add Same-Owner FK'}
                        </Button>
                      </Group>
                    </Stack>
                  </Card>
                )}
              </Stack>
            </Accordion.Panel>
          </Accordion.Item>
        )}

        {/* 3c. Non-Overlapping Date Intervals (Bookings / Schedules / Effective Windows) */}
        {(dateColumnOptions.length >= 2 || nonOverlappingRanges.length > 0) && (
          <Accordion.Item value="intervals">
            <Accordion.Control icon={<Calendar size={16} />}>
              <Group gap="xs">
                <Text fw={600} size="sm">{RULE_GUIDE_META.intervals.title}</Text>
                <RuleExamplePopover ruleId="intervals" />
                {nonOverlappingRanges.length > 0 && <Badge size="xs" color="orange">{nonOverlappingRanges.length}</Badge>}
              </Group>
            </Accordion.Control>
            <Accordion.Panel>
              <Stack gap="xs">
                <Text size="xs" c="dimmed">
                  Schedule conflict-free date ranges per resource or parent (e.g. room bookings, physician shifts, or contiguous rate windows)
                  with optional capacity limits, Mon–Fri business-day snapping, and blackout dates.
                </Text>
                {nonOverlappingRanges.map((nr, i) => (
                  <Group
                    key={i}
                    justify="space-between"
                    p={8}
                    bg={editingNrIdx === i ? 'var(--mantine-color-orange-light)' : undefined}
                    style={{ border: '1px solid var(--mantine-color-default-border)', borderRadius: 6 }}
                  >
                    <Group gap="xs" wrap="wrap">
                      <Badge size="xs" color="orange" variant="light">
                        {nr.contiguous ? 'Contiguous' : `Max ${nr.maxConcurrent ?? 1} concurrent`}
                      </Badge>
                      <Text size="xs" fw={600}>{nr.name || `${nr.startColumn}..${nr.endColumn}`}</Text>
                      <Code>
                        [{nr.startColumn} .. {nr.endColumn}] ({nr.minDurationDays ?? 1}–{nr.maxDurationDays ?? 7}d)
                        {nr.partitionColumns?.length ? ` per (${nr.partitionColumns.join(', ')})` : ''}
                      </Code>
                    </Group>
                    {canEdit && (
                      <Group gap={4}>
                        <Tooltip label="Edit schedule rule">
                          <ActionIcon size="xs" color="yellow.8" variant="subtle" onClick={() => startEditNr(i)}>
                            <Pencil size={12} />
                          </ActionIcon>
                        </Tooltip>
                        <Tooltip label="Delete schedule rule">
                          <ActionIcon className="sdg-danger-hover"
                            size="xs"
                            color="gray"
                            variant="subtle"
                            onClick={() => {
                              const prev = nonOverlappingRanges;
                              onUpdateTableConfig({ nonOverlappingRanges: nonOverlappingRanges.filter((_, idx) => idx !== i) });
                              if (editingNrIdx === i) resetNrForm();
                              showUndoDeleteNotification(`Removed "${nr.name || 'Non-overlapping schedule'}"`, { nonOverlappingRanges: prev });
                            }}
                          >
                            <Trash2 size={12} />
                          </ActionIcon>
                        </Tooltip>
                      </Group>
                    )}
                  </Group>
                ))}
                {canEdit && (
                  <Card withBorder p="xs" radius="sm">
                    <Stack gap="xs">
                      {editingNrIdx != null && (
                        <Group justify="space-between">
                          <Text size="xs" fw={600} c="yellow.8">Editing Interval Rule #{editingNrIdx + 1}</Text>
                          <Button size="compact-xs" variant="light" color="red" leftSection={<X size={11} />} onClick={resetNrForm}>Cancel Edit</Button>
                        </Group>
                      )}
                      <SimpleGrid cols={{ base: 1, sm: 2 }} spacing="xs">
                        <TextInput size="xs" label="Rule Name" placeholder="Exclusive room booking" value={nrName} onChange={(e) => setNrName(e.currentTarget.value)} />
                        <Select size="xs" label="Start Date Column" data={dateColumnOptions} value={nrStartCol} onChange={setNrStartCol} />
                        <Select size="xs" label="End Date Column" data={dateColumnOptions} value={nrEndCol} onChange={setNrEndCol} />
                        <Select
                          size="xs"
                          label="Earliest Start Date"
                          data={anchorDropdownData}
                          value={
                            parseAnchorParentCol(nrAnchorExpr)
                              ? `col::${parseAnchorParentCol(nrAnchorExpr)}`
                              : !nrAnchorExpr
                                ? '__NONE__'
                                : null
                          }
                          onChange={(v) => {
                            if (!v || v === '__NONE__') setNrAnchorExpr('');
                            else if (v.startsWith('col::')) setNrAnchorExpr(`#parent['${v.slice(5)}']`);
                          }}
                        />
                      </SimpleGrid>
                      <SimpleGrid cols={{ base: 1, sm: 5 }} spacing="xs">
                        <MultiSelect
                          size="xs"
                          label="No Overlap Per (opt)"
                          placeholder="Blank = per parent"
                          data={columnOptions}
                          value={nrPartitionCols}
                          onChange={setNrPartitionCols}
                        />
                        <NumberInput size="xs" label="Min Duration (d)" min={0} value={nrDurMin} onChange={setNrDurMin} />
                        <NumberInput size="xs" label="Max Duration (d)" min={0} value={nrDurMax} onChange={setNrDurMax} />
                        <NumberInput size="xs" label="Min Gap (d)" min={0} value={nrGapMin} onChange={setNrGapMin} disabled={nrContiguous} />
                        <NumberInput size="xs" label="Max Gap (d)" min={0} value={nrGapMax} onChange={setNrGapMax} disabled={nrContiguous} />
                      </SimpleGrid>
                      <Group align="flex-end" gap="sm" wrap="wrap">
                        <NumberInput size="xs" label="Max Allowed at Same Time" min={1} max={100} w={165} value={nrMaxConcurrent} onChange={setNrMaxConcurrent} />
                        <TextInput
                          size="xs"
                          label="Blackout Dates (YYYY-MM-DD, comma-sep)"
                          placeholder="2026-07-04, 2026-12-25"
                          style={{ flex: 1, minWidth: 200 }}
                          value={nrBlackouts}
                          onChange={(e) => setNrBlackouts(e.currentTarget.value)}
                        />
                        <Switch size="xs" label="Back-to-back (no gap)" pb={6} checked={nrContiguous} onChange={(e) => setNrContiguous(e.currentTarget.checked)} />
                        <Switch size="xs" label="Business days (Mon–Fri)" pb={6} checked={nrBizDays} onChange={(e) => setNrBizDays(e.currentTarget.checked)} />
                        <Button
                          size="xs"
                          color={editingNrIdx != null ? 'orange' : undefined}
                          leftSection={editingNrIdx != null ? <Check size={13} /> : <Plus size={13} />}
                          disabled={!nrStartCol || !nrEndCol || nrStartCol === nrEndCol}
                          onClick={saveNonOverlappingRange}
                        >
                          {editingNrIdx != null ? 'Update Schedule' : 'Add Schedule'}
                        </Button>
                      </Group>
                    </Stack>
                  </Card>
                )}
              </Stack>
            </Accordion.Panel>
          </Accordion.Item>
        )}

        {/* 4. Either / Or Columns (XOR) */}
        <Accordion.Item value="xor">
          <Accordion.Control icon={<Split size={16} />}>
            <Group gap="xs">
              <Text fw={600} size="sm">{RULE_GUIDE_META.xor.title}</Text>
              <RuleExamplePopover ruleId="xor" />
              {exclusiveGroups.length > 0 && <Badge size="xs" color="orange">{exclusiveGroups.length}</Badge>}
            </Group>
          </Accordion.Control>
          <Accordion.Panel>
            <Stack gap="xs">
              <Text size="xs" c="dimmed">
                Ensure each generated row populates <strong>exactly one</strong> (or at most one) of the selected nullable columns while forcing the other branches to <Code>NULL</Code>.
              </Text>
              {exclusiveGroups.map((eg, i) => (
                <Group
                  key={i}
                  justify="space-between"
                  p={8}
                  bg={editingXorIdx === i ? 'var(--mantine-color-orange-light)' : undefined}
                  style={{ border: '1px solid var(--mantine-color-default-border)', borderRadius: 6 }}
                >
                  <Group gap="xs">
                    <Badge size="xs" color="orange">{eg.required !== false ? 'EXACTLY 1' : 'AT MOST 1'}</Badge>
                    <Text size="xs" fw={500}>{eg.name}</Text>
                    <Code>{eg.columns.join(' OR ')}</Code>
                  </Group>
                  {canEdit && (
                    <Group gap={4}>
                      <Tooltip label="Edit XOR group">
                        <ActionIcon size="xs" color="orange" variant="subtle" onClick={() => startEditXor(i)}>
                          <Pencil size={12} />
                        </ActionIcon>
                      </Tooltip>
                      <Tooltip label="Delete XOR group">
                        <ActionIcon className="sdg-danger-hover" size="xs" color="gray" variant="subtle" onClick={() => {
                          const prev = exclusiveGroups;
                          onUpdateTableConfig({ exclusiveGroups: exclusiveGroups.filter((_, idx) => idx !== i) });
                          if (editingXorIdx === i) resetXorForm();
                          showUndoDeleteNotification(`Removed "${eg.name || 'XOR rule'}"`, { exclusiveGroups: prev });
                        }}>
                          <Trash2 size={12} />
                        </ActionIcon>
                      </Tooltip>
                    </Group>
                  )}
                </Group>
              ))}
              {canEdit && (
                nullableColumnOptions.length >= 2 ? (
                  <Card withBorder p="xs" radius="sm">
                    <Stack gap="xs">
                      {editingXorIdx != null && (
                        <Group justify="space-between">
                          <Text size="xs" fw={600} c="orange">Editing XOR Rule #{editingXorIdx + 1}</Text>
                          <Button size="compact-xs" variant="light" color="red" leftSection={<X size={11} />} onClick={resetXorForm}>Cancel Edit</Button>
                        </Group>
                      )}
                      <Group align="flex-end" gap="xs">
                        <TextInput size="xs" label="Rule Name" placeholder="Payment Method XOR" value={xorName} onChange={(e) => setXorName(e.currentTarget.value)} style={{ flex: 1 }} />
                        <MultiSelect size="xs" label="Nullable Columns (pick 2+)" data={nullableColumnOptions} value={xorCols} onChange={setXorCols} style={{ flex: 2 }} />
                        <Switch size="xs" label="Required" checked={xorReq} onChange={(e) => setXorReq(e.currentTarget.checked)} mb={6} />
                        <Button size="xs" leftSection={editingXorIdx != null ? <Check size={13} /> : <Plus size={13} />} onClick={saveExclusiveGroup} disabled={xorCols.length < 2}>
                          {editingXorIdx != null ? 'Update XOR' : 'Add XOR'}
                        </Button>
                      </Group>
                    </Stack>
                  </Card>
                ) : (
                  <Text size="xs" c="dimmed" fs="italic">
                    Requires at least 2 nullable columns on this table.
                  </Text>
                )
              )}
            </Stack>
          </Accordion.Panel>
        </Accordion.Item>

        {/* 5. Conditional / Logical Unique Keys */}
        <Accordion.Item value="unique">
          <Accordion.Control icon={<KeyRound size={16} />}>
            <Group gap="xs">
              <Text fw={600} size="sm">{RULE_GUIDE_META.unique.title}</Text>
              <RuleExamplePopover ruleId="unique" />
              {logicalUniques.length > 0 && <Badge size="xs" color="gray">{logicalUniques.length}</Badge>}
            </Group>
          </Accordion.Control>
          <Accordion.Panel>
            <Stack gap="xs">
              <Text size="xs" c="dimmed">
                Enforce uniqueness across one or more columns even without a physical SQL <Code>UNIQUE</Code> constraint — with an optional filter (e.g., at most 1 <Code>ACTIVE</Code> record per key).
              </Text>
              {logicalUniques.map((luk, i) => (
                <Group
                  key={i}
                  justify="space-between"
                  p={8}
                  bg={editingLukIdx === i ? 'var(--mantine-color-gray-light)' : undefined}
                  style={{ border: '1px solid var(--mantine-color-default-border)', borderRadius: 6 }}
                >
                  <Group gap="xs">
                    <Text size="xs" fw={500}>{luk.name}</Text>
                    <Code>({luk.columns.join(', ')})</Code>
                    {luk.where && <Text size="xs" c="dimmed">when {formatSpelToPlainEnglish(luk.where)}</Text>}
                  </Group>
                  {canEdit && (
                    <Group gap={4}>
                      <Tooltip label="Edit unique key">
                        <ActionIcon size="xs" color="gray" variant="subtle" onClick={() => startEditLuk(i)}>
                          <Pencil size={12} />
                        </ActionIcon>
                      </Tooltip>
                      <Tooltip label="Delete unique key">
                        <ActionIcon className="sdg-danger-hover" size="xs" color="gray" variant="subtle" onClick={() => {
                          const prev = logicalUniques;
                          onUpdateTableConfig({ logicalUniqueKeys: logicalUniques.filter((_, idx) => idx !== i) });
                          if (editingLukIdx === i) resetLukForm();
                          showUndoDeleteNotification(`Removed "${luk.name || 'Unique key'}"`, { logicalUniqueKeys: prev });
                        }}>
                          <Trash2 size={12} />
                        </ActionIcon>
                      </Tooltip>
                    </Group>
                  )}
                </Group>
              ))}
              {canEdit && (
                <Card withBorder p="xs" radius="sm">
                  <Stack gap="xs">
                    {editingLukIdx != null && (
                      <Group justify="space-between">
                        <Text size="xs" fw={600} c="gray">Editing Unique Key #{editingLukIdx + 1}</Text>
                        <Button size="compact-xs" variant="light" color="red" leftSection={<X size={11} />} onClick={resetLukForm}>Cancel Edit</Button>
                      </Group>
                    )}
                    <Group align="flex-end" gap="xs">
                      <TextInput size="xs" label="Rule Name" placeholder="One ACTIVE per org + module" value={lukName} onChange={(e) => setLukName(e.currentTarget.value)} style={{ flex: 1 }} />
                      <MultiSelect size="xs" label="Unique Columns" data={columnOptions} value={lukCols} onChange={setLukCols} style={{ flex: 2 }} />
                    </Group>
                    <VisualConditionBuilder
                      variable="row"
                      columns={columnOptions}
                      value={lukWhere}
                      onChange={setLukWhere}
                      label="Optional filter (leave blank to enforce across all rows)"
                      placeholderValue="e.g. ACTIVE"
                    />
                    <Group justify="flex-end">
                      <Button size="xs" leftSection={editingLukIdx != null ? <Check size={13} /> : <Plus size={13} />} onClick={saveLogicalUnique} disabled={lukCols.length === 0}>
                        {editingLukIdx != null ? 'Update Unique Key' : 'Add Unique Key'}
                      </Button>
                    </Group>
                  </Stack>
                </Card>
              )}
            </Stack>
          </Accordion.Panel>
        </Accordion.Item>

        {/* 6. Row-Level Validation Rules */}
        <Accordion.Item value="row-rules">
          <Accordion.Control icon={<Layers size={16} />}>
            <Group gap="xs">
              <Text fw={600} size="sm">{RULE_GUIDE_META['row-rules'].title}</Text>
              <RuleExamplePopover ruleId="row-rules" />
              {rowInvariants.length > 0 && <Badge size="xs" color="gray">{rowInvariants.length}</Badge>}
            </Group>
          </Accordion.Control>
          <Accordion.Panel>
            <Stack gap="xs">
              <Text size="xs" c="dimmed">
                Enforce custom row-level conditions during generation (automatically retries any candidate row that violates the rule).
              </Text>
              {rowInvariants.map((ri, i) => (
                <Group
                  key={i}
                  justify="space-between"
                  p={8}
                  bg={editingRiIdx === i ? 'var(--mantine-color-gray-light)' : undefined}
                  style={{ border: '1px solid var(--mantine-color-default-border)', borderRadius: 6 }}
                >
                  <Group gap="xs">
                    <Text size="xs" fw={500}>{ri.name}</Text>
                    <Code>{formatSpelToPlainEnglish(ri.expression)}</Code>
                  </Group>
                  {canEdit && (
                    <Group gap={4}>
                      <Tooltip label="Edit row rule">
                        <ActionIcon size="xs" color="gray" variant="subtle" onClick={() => startEditRi(i)}>
                          <Pencil size={12} />
                        </ActionIcon>
                      </Tooltip>
                      <Tooltip label="Delete row rule">
                        <ActionIcon className="sdg-danger-hover" size="xs" color="gray" variant="subtle" onClick={() => {
                          const prev = rowInvariants;
                          onUpdateTableConfig({ rowInvariants: rowInvariants.filter((_, idx) => idx !== i) });
                          if (editingRiIdx === i) resetRiForm();
                          showUndoDeleteNotification(`Removed "${ri.name || 'Row rule'}"`, { rowInvariants: prev });
                        }}>
                          <Trash2 size={12} />
                        </ActionIcon>
                      </Tooltip>
                    </Group>
                  )}
                </Group>
              ))}
              {canEdit && (
                <Card withBorder p="xs" radius="sm">
                  <Stack gap="xs">
                    {editingRiIdx != null && (
                      <Group justify="space-between">
                        <Text size="xs" fw={600} c="gray">Editing Row Rule #{editingRiIdx + 1}</Text>
                        <Button size="compact-xs" variant="light" color="red" leftSection={<X size={11} />} onClick={resetRiForm}>Cancel Edit</Button>
                      </Group>
                    )}
                    <TextInput size="xs" label="Rule Name" placeholder="Amount must be positive" value={riName} onChange={(e) => setRiName(e.currentTarget.value)} />
                    <VisualConditionBuilder
                      variable="row"
                      columns={columnOptions}
                      value={riExpr}
                      onChange={setRiExpr}
                      label="Every generated row must satisfy"
                      placeholderValue="e.g. 0"
                    />
                    <Group justify="flex-end">
                      <Button size="xs" leftSection={editingRiIdx != null ? <Check size={13} /> : <Plus size={13} />} onClick={saveRowInvariant} disabled={!riExpr.trim()}>
                        {editingRiIdx != null ? 'Update Row Rule' : 'Add Row Rule'}
                      </Button>
                    </Group>
                  </Stack>
                </Card>
              )}
            </Stack>
          </Accordion.Panel>
        </Accordion.Item>

        {/* 6b. Linked Columns (Same-Table & Cross-Table Conditional Gaussian Copula) */}
        {(numericColumnOptions.length + dateColumnOptions.length >= 2 ||
          (hasParentFks && numericColumnOptions.length + dateColumnOptions.length >= 1) ||
          linkedColumns.length > 0) && (
          <Accordion.Item value="linked-columns">
            <Accordion.Control icon={<Link2 size={16} />}>
              <Group gap="xs">
                <Text fw={600} size="sm">{RULE_GUIDE_META['linked-columns'].title}</Text>
                <RuleExamplePopover ruleId="linked-columns" />
                {linkedColumns.length > 0 && <Badge size="xs" color="indigo">{linkedColumns.length}</Badge>}
              </Group>
            </Accordion.Control>
            <Accordion.Panel>
              <LinkedColumnsEditor
                table={table}
                allTables={allTables}
                projectConfig={projectConfig}
                tableConfig={tableConfig}
                canEdit={canEdit}
                onUpdate={(next) => onUpdateTableConfig({ linkedColumns: next })}
              />
            </Accordion.Panel>
          </Accordion.Item>
        )}

        {/* 6c. Correlated Nullability ("Blank Together") */}
        {(nullableColumnOptions.length >= 2 || nullGroups.length > 0) && (
          <Accordion.Item value="null-groups">
            <Accordion.Control icon={<EyeOff size={16} />}>
              <Group gap="xs">
                <Text fw={600} size="sm">{RULE_GUIDE_META['null-groups'].title}</Text>
                <RuleExamplePopover ruleId="null-groups" />
                {nullGroups.length > 0 && <Badge size="xs" color="gray">{nullGroups.length}</Badge>}
              </Group>
            </Accordion.Control>
            <Accordion.Panel>
              <NullGroupsEditor
                table={table}
                tableConfig={tableConfig}
                canEdit={canEdit}
                onUpdate={(next) => onUpdateTableConfig({ nullGroups: next })}
              />
            </Accordion.Panel>
          </Accordion.Item>
        )}

        {/* 6d. Sequential Time-Series Drift (AR(1) / Random Walk) */}
        {(numericColumnOptions.length >= 1 || timeSeriesDrifts.length > 0) && (
          <Accordion.Item value="time-series">
            <Accordion.Control icon={<TrendingUp size={16} />}>
              <Group gap="xs">
                <Text fw={600} size="sm">{RULE_GUIDE_META['time-series'].title}</Text>
                <RuleExamplePopover ruleId="time-series" />
                {timeSeriesDrifts.length > 0 && <Badge size="xs" color="gray">{timeSeriesDrifts.length}</Badge>}
              </Group>
            </Accordion.Control>
            <Accordion.Panel>
              <TimeSeriesDriftsEditor
                table={table}
                allTables={allTables}
                tableConfig={tableConfig}
                canEdit={canEdit}
                onUpdate={(next) => onUpdateTableConfig({ timeSeriesDrifts: next })}
              />
            </Accordion.Panel>
          </Accordion.Item>
        )}

        {/* 6e. Joint Categorical Dependencies (CPT) */}
        {(table.columns.length >= 2 || categoricalDependencies.length > 0) && (
          <Accordion.Item value="cat-deps">
            <Accordion.Control icon={<ListTree size={16} />}>
              <Group gap="xs">
                <Text fw={600} size="sm">{RULE_GUIDE_META['cat-deps'].title}</Text>
                <RuleExamplePopover ruleId="cat-deps" />
                {categoricalDependencies.length > 0 && <Badge size="xs" color="gray">{categoricalDependencies.length}</Badge>}
              </Group>
            </Accordion.Control>
            <Accordion.Panel>
              <CategoricalDependenciesEditor
                table={table}
                allTables={allTables}
                tableConfig={tableConfig}
                canEdit={canEdit}
                onUpdate={(next) => onUpdateTableConfig({ categoricalDependencies: next })}
              />
            </Accordion.Panel>
          </Accordion.Item>
        )}

        {/* 7. Self-Referencing Hierarchy Depth Limit */}
        {hasSelfRefFk && (
          <Accordion.Item value="hierarchy">
            <Accordion.Control icon={<GitBranch size={16} />}>
              <Group gap="xs">
                <Text fw={600} size="sm">{RULE_GUIDE_META.hierarchy.title}</Text>
                <RuleExamplePopover ruleId="hierarchy" />
                {selfRef != null && <Badge size="xs" color="indigo">Max ≤ {selfRef.maxDepth ?? 5}</Badge>}
              </Group>
            </Accordion.Control>
            <Accordion.Panel>
              <Card withBorder p="xs" radius="sm">
                <Stack gap="xs">
                  <Group justify="space-between">
                    <Text size="xs" c="dimmed">
                      Guarantees an acyclic hierarchy tree for self-referencing foreign keys whose depth never exceeds <Code>Max Tree Depth</Code>.
                    </Text>
                    {canEdit && selfRef != null && (
                      <Button
                        size="compact-xs"
                        variant="light"
                        color="red"
                        leftSection={<Trash2 size={11} />}
                        onClick={() => {
                          const prev = selfRef;
                          onUpdateTableConfig({ selfRefHierarchy: undefined });
                          showUndoDeleteNotification('Removed Self-Referencing Tree Depth Limit', { selfRefHierarchy: prev });
                        }}
                      >
                        Remove Limit
                      </Button>
                    )}
                  </Group>
                  <SimpleGrid cols={{ base: 1, sm: 2 }} spacing="xs">
                    <NumberInput
                      size="xs"
                      label="Max Tree Depth"
                      min={1}
                      max={50}
                      disabled={!canEdit}
                      value={selfRef?.maxDepth ?? 5}
                      onChange={(v) => onUpdateTableConfig({
                        selfRefHierarchy: { maxDepth: Number(v) || 5, rootRate: selfRef?.rootRate ?? 0.1 },
                      })}
                    />
                    <NumberInput
                      size="xs"
                      label="Top-Level Root Chance (%)"
                      min={0}
                      max={100}
                      step={5}
                      suffix="%"
                      disabled={!canEdit}
                      value={Math.round((selfRef?.rootRate ?? 0.1) * 100)}
                      onChange={(v) => onUpdateTableConfig({
                        selfRefHierarchy: { maxDepth: selfRef?.maxDepth ?? 5, rootRate: Math.min(1, Math.max(0, (Number(v) || 10) / 100)) },
                      })}
                    />
                  </SimpleGrid>
                </Stack>
              </Card>
            </Accordion.Panel>
          </Accordion.Item>
        )}
      </Accordion>
    </Stack>
  );
}
