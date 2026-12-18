import { useMemo, useState } from 'react';
import {
  ActionIcon,
  Alert,
  Badge,
  Button,
  Card,
  Code,
  Divider,
  Drawer,
  Group,
  Modal,
  MultiSelect,
  NumberInput,
  Popover,
  Select,
  SimpleGrid,
  Stack,
  Switch,
  Table,
  Text,
  TextInput,
  ThemeIcon,
  Title,
  Tooltip,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import {
  ArrowRight,
  Calendar,
  ExternalLink,
  EyeOff,
  GitBranch,
  GitFork,
  KeyRound,
  Link2,
  ListTree,
  Pencil,
  Percent,
  Plus,
  RotateCcw,
  Save,
  ShieldCheck,
  Sparkles,
  Split,
  Trash2,
  TrendingUp,
  Workflow,
} from 'lucide-react';
import {
  formatSqlTableName,
  formatTableId,
  type BusinessInvariantConfig,
  type ProjectConfig,
  type ScopedFkFallbackPolicy,
  type SchemaResponse,
  type TableConfig,
  type TableDef,
} from '../types';
import {
  formatSpelToPlainEnglish,
  VisualConditionBuilder,
  type ParentColumnSource,
} from './VisualConditionBuilder';
import { BusinessRulesPanel, type BusinessRuleSectionId } from './BusinessRulesPanel';
import { BUSINESS_RULE_GUIDES, RuleExamplePopover, type RuleGuideId } from './RuleExamplePopover';

interface BusinessRulesOverviewProps {
  workspace: string;
  schema: SchemaResponse;
  config: ProjectConfig;
  isDirty: boolean;
  canEdit?: boolean;
  onConfigChange: (updated: ProjectConfig) => void;
  onSaveConfig: (updated: ProjectConfig) => Promise<void>;
  onRevertConfig: () => void;
  onJumpToTable: (tableKey: string, focusSection?: BusinessRuleSectionId) => void;
}

type WizardRuleKind =
  | 'cardinality'
  | 'lifecycle'
  | 'state-machine'
  | 'split'
  | 'scoped-fk'
  | 'intervals'
  | 'xor'
  | 'unique';

interface RuleRowSummary {
  id: string;
  tableKey: string;
  configKey: string;
  tableLabel: string;
  sectionId: BusinessRuleSectionId;
  category: string;
  badgeColor: string;
  summary: string;
  detail: string;
  confirmDeleteLabel?: string;
  verified: boolean;
  onToggleVerify?: () => void;
  onDelete: () => void;
}

export function countProjectBusinessRules(config: ProjectConfig | null): number {
  if (!config?.tables) return 0;
  let total = 0;
  for (const tc of Object.values(config.tables)) {
    total += (tc.parentCardinalityRules ?? []).length;
    if (tc.lifecycleChain?.steps?.length) total += 1;
    if (tc.stateMachine?.states?.length) total += 1;
    total += (tc.siblingSplits ?? []).length;
    total += (tc.scopedForeignKeys ?? []).length;
    total += (tc.nonOverlappingRanges ?? []).length;
    total += (tc.exclusiveGroups ?? []).length;
    total += (tc.logicalUniqueKeys ?? []).length;
    total += (tc.rowInvariants ?? []).length;
    total += (tc.linkedColumns ?? []).length;
    total += (tc.nullGroups ?? []).length;
    total += (tc.timeSeriesDrifts ?? []).length;
    total += (tc.categoricalDependencies ?? []).length;
    if (tc.selfRefHierarchy != null) total += 1;
  }
  return total;
}

export function BusinessRulesOverview({
  workspace,
  schema,
  config,
  isDirty,
  canEdit = true,
  onConfigChange,
  onSaveConfig,
  onRevertConfig,
  onJumpToTable,
}: BusinessRulesOverviewProps) {
  const [saving, setSaving] = useState(false);
  const [wizardOpen, setWizardOpen] = useState(false);
  const [wizardKind, setWizardKind] = useState<WizardRuleKind>('cardinality');
  const [selectedTableKey, setSelectedTableKey] = useState<string | null>(null);
  const [autoVerify, setAutoVerify] = useState(true);

  // Slide-over rule editor drawer (keeps user right inside Business Rules & Lifecycles!)
  const [drawerTarget, setDrawerTarget] = useState<{ tableKey: string; sectionId: BusinessRuleSectionId } | null>(null);
  const [confirmDeleteId, setConfirmDeleteId] = useState<string | null>(null);

  // Wizard inputs
  const [ruleName, setRuleName] = useState('');
  const [condWhen, setCondWhen] = useState('');
  const [minCount, setMinCount] = useState<number | string>(1);
  const [maxCount, setMaxCount] = useState<number | string>(4);
  const [seqCol, setSeqCol] = useState<string | null>(null);
  const [dateCol, setDateCol] = useState<string | null>(null);
  const [anchorCol, setAnchorCol] = useState<string | null>(null);
  const [typeCol, setTypeCol] = useState<string | null>(null);
  const [step1Val, setStep1Val] = useState('CREATED');
  const [step2Val, setStep2Val] = useState('UPDATED');
  const [step3Val, setStep3Val] = useState('CLOSED');
  const [splitCol, setSplitCol] = useState<string | null>(null);
  const [splitTotal, setSplitTotal] = useState<number | string>(100);
  const [splitMode, setSplitMode] = useState<'PARTITION' | 'BALANCED_PAIRS'>('PARTITION');
  const [multiCols, setMultiCols] = useState<string[]>([]);
  const [xorRequired, setXorRequired] = useState(true);
  // New Tier-1 wizard inputs (Same-Owner FK, State Machine, Non-Overlapping Intervals)
  const [wizSfkFkCol, setWizSfkFkCol] = useState<string | null>(null);
  const [wizSfkMatchCol, setWizSfkMatchCol] = useState<string | null>(null);
  const [wizSfkLocalCol, setWizSfkLocalCol] = useState<string | null>(null);
  const [wizSfkFallback, setWizSfkFallback] = useState<ScopedFkFallbackPolicy>('NULL_IF_NULLABLE');
  const [wizSmInit, setWizSmInit] = useState('SUBMITTED');
  const [wizSmMid, setWizSmMid] = useState('IN_REVIEW');
  const [wizSmAccept, setWizSmAccept] = useState('APPROVED');
  const [wizSmReject, setWizSmReject] = useState('REJECTED');
  const [wizNrStartCol, setWizNrStartCol] = useState<string | null>(null);
  const [wizNrEndCol, setWizNrEndCol] = useState<string | null>(null);
  const [wizNrDurMin, setWizNrDurMin] = useState<number | string>(2);
  const [wizNrDurMax, setWizNrDurMax] = useState<number | string>(7);
  const [wizNrContiguous, setWizNrContiguous] = useState(false);
  const [wizNrMaxConc, setWizNrMaxConc] = useState<number | string>(1);

  const tableByKey = useMemo(() => {
    const map = new Map<string, TableDef>();
    for (const t of schema.tables) map.set(formatTableId(t.id), t);
    return map;
  }, [schema.tables]);

  const childTables = useMemo(
    () => schema.tables.filter((t) => t.foreignKeys.some((fk) => formatTableId(fk.targetTable) !== formatTableId(t.id))),
    [schema.tables]
  );

  const multiParentTables = useMemo(
    () =>
      schema.tables.filter(
        (t) => t.foreignKeys.filter((fk) => formatTableId(fk.targetTable) !== formatTableId(t.id)).length >= 2
      ),
    [schema.tables]
  );

  const multiDateTables = useMemo(
    () =>
      schema.tables.filter(
        (t) => t.columns.filter((c) => ['DATE', 'TIMESTAMP'].includes(c.logicalType)).length >= 2
      ),
    [schema.tables]
  );

  const wizardTableOptions = useMemo(() => {
    const list =
      wizardKind === 'cardinality' || wizardKind === 'lifecycle' || wizardKind === 'state-machine' || wizardKind === 'split'
        ? childTables
        : wizardKind === 'scoped-fk'
          ? (multiParentTables.length > 0 ? multiParentTables : childTables)
          : wizardKind === 'intervals'
            ? (multiDateTables.length > 0 ? multiDateTables : schema.tables)
            : schema.tables;
    return list.map((t) => ({ value: formatTableId(t.id), label: formatSqlTableName(t.id) }));
  }, [wizardKind, childTables, multiParentTables, multiDateTables, schema.tables]);

  const activeTableDef = selectedTableKey ? tableByKey.get(selectedTableKey) ?? null : null;
  const externalParentFks = useMemo(
    () =>
      activeTableDef
        ? activeTableDef.foreignKeys.filter((f) => formatTableId(f.targetTable) !== formatTableId(activeTableDef.id))
        : [],
    [activeTableDef]
  );
  const drivingParentDef = useMemo(() => {
    const fk = externalParentFks[0];
    if (!fk) return null;
    return tableByKey.get(formatTableId(fk.targetTable)) ?? null;
  }, [externalParentFks, tableByKey]);

  const wizardParentSources = useMemo<ParentColumnSource[]>(() => {
    const out: ParentColumnSource[] = [];
    const seen = new Set<string>();
    for (let i = 0; i < externalParentFks.length; i++) {
      const fk = externalParentFks[i];
      const targetFq = formatTableId(fk.targetTable);
      const fkCol = fk.sourceColumns[0] ?? fk.targetTable.name;
      if (seen.has(`${fkCol}::${targetFq}`)) continue;
      seen.add(`${fkCol}::${targetFq}`);
      const pDef = tableByKey.get(targetFq);
      if (!pDef) continue;
      out.push({
        fkColumn: fkCol,
        parentName: pDef.id.name,
        isDriving: i === 0,
        columns: pDef.columns.map((c) => c.name),
      });
    }
    return out;
  }, [externalParentFks, tableByKey]);

  const parentColOptions = drivingParentDef?.columns.map((c) => c.name) ?? [];
  const tableColOptions = activeTableDef?.columns.map((c) => c.name) ?? [];
  const nullableColOptions = activeTableDef?.columns.filter((c) => c.nullable).map((c) => c.name) ?? [];
  const numericColOptions =
    activeTableDef?.columns.filter((c) => ['INTEGER', 'BIGINT', 'DECIMAL', 'DOUBLE'].includes(c.logicalType)).map((c) => c.name) ?? [];
  const dateColOptions =
    activeTableDef?.columns.filter((c) => ['DATE', 'TIMESTAMP'].includes(c.logicalType)).map((c) => c.name) ?? [];
  const parentDateColOptions =
    drivingParentDef?.columns.filter((c) => ['DATE', 'TIMESTAMP'].includes(c.logicalType)).map((c) => c.name) ?? [];
  const wizScopedTargetCols = useMemo(() => {
    if (!wizSfkFkCol) return [];
    const fk = externalParentFks.find((f) => f.sourceColumns[0] === wizSfkFkCol);
    if (!fk) return [];
    return tableByKey.get(formatTableId(fk.targetTable))?.columns.map((c) => c.name) ?? [];
  }, [wizSfkFkCol, externalParentFks, tableByKey]);

  // Flatten all configured rules across all tables into plain-English rows with direct Delete (+ Undo), Verify Toggle & Slide-Over Edit
  const summaries = useMemo<RuleRowSummary[]>(() => {
    const out: RuleRowSummary[] = [];
    const invariants = config.invariants ?? [];

    const sameTbl = (a?: string, fq?: string, label?: string, name?: string) => {
      if (!a) return false;
      const n = a.toLowerCase();
      return n === fq?.toLowerCase() || n === label?.toLowerCase() || n === name?.toLowerCase();
    };

    const deleteWithUndo = (desc: string, nextConfig: ProjectConfig) => {
      const prevConfig = config;
      onConfigChange(nextConfig);
      const id = `undo-overview-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`;
      notifications.show({
        id,
        color: 'gray',
        autoClose: 6000,
        title: 'Business rule removed',
        message: (
          <Group justify="space-between" gap="xs" wrap="nowrap">
            <Text size="xs">{desc}</Text>
            <Button
              size="compact-xs"
              variant="light"
              color="indigo"
              leftSection={<RotateCcw size={11} />}
              onClick={() => {
                onConfigChange(prevConfig);
                notifications.hide(id);
              }}
            >
              Undo
            </Button>
          </Group>
        ),
      });
    };

    const toggleInvariant = (matchIdx: number, factory: () => BusinessInvariantConfig) => {
      if (matchIdx >= 0) {
        onConfigChange({ ...config, invariants: invariants.filter((_, i) => i !== matchIdx) });
      } else {
        onConfigChange({ ...config, invariants: [...invariants, factory()] });
      }
    };

    for (const t of schema.tables) {
      const fq = formatTableId(t.id);
      const label = formatSqlTableName(t.id);
      const configKey = config.tables?.[fq]
        ? fq
        : config.tables?.[label]
          ? label
          : config.tables?.[t.id.name]
            ? t.id.name
            : fq;
      const tc = config.tables?.[configKey];
      if (!tc) continue;

      const makeUpdatedConfig = (patch: Partial<TableConfig>): ProjectConfig => ({
        ...config,
        tables: {
          ...(config.tables ?? {}),
          [configKey]: { ...tc, ...patch },
        },
      });

      const defaultParentFk = t.foreignKeys.find((fk) => formatTableId(fk.targetTable) !== fq);
      const parentKey = tc.parentTable || (defaultParentFk ? formatTableId(defaultParentFk.targetTable) : undefined);

      (tc.parentCardinalityRules ?? []).forEach((r, idx) => {
        const expectedWhen = r.when ? r.when.replace(/#parent\[/g, '#row[') : undefined;
        const matchIdx = invariants.findIndex(
          (inv) =>
            inv.type === 'PARENT_CHILD_CARDINALITY' &&
            sameTbl(inv.childTable, fq, label, t.id.name) &&
            (inv.minCount ?? null) === r.minPerParent &&
            (inv.maxCount ?? null) === r.maxPerParent &&
            (!expectedWhen || !inv.when || inv.when.trim() === expectedWhen.trim())
        );
        out.push({
          id: `${fq}::pcr::${idx}`,
          tableKey: fq,
          configKey,
          tableLabel: label,
          sectionId: 'cardinality',
          category: BUSINESS_RULE_GUIDES.cardinality.shortBadge,
          badgeColor: 'indigo',
          summary: r.name || 'Conditional child count',
          detail: `When ${formatSpelToPlainEnglish(r.when)} → generate ${r.minPerParent}–${r.maxPerParent} row(s)`,
          verified: matchIdx >= 0,
          onToggleVerify: parentKey
            ? () =>
                toggleInvariant(matchIdx, () => ({
                  name: `Verify: ${r.name || `${t.id.name} (${r.minPerParent}–${r.maxPerParent})`}`,
                  type: 'PARENT_CHILD_CARDINALITY',
                  table: parentKey,
                  childTable: fq,
                  when: expectedWhen,
                  minCount: r.minPerParent,
                  maxCount: r.maxPerParent,
                }))
            : undefined,
          onDelete: () =>
            deleteWithUndo(
              `Removed "${r.name || 'Conditional child count'}" on ${label}`,
              makeUpdatedConfig({
                parentCardinalityRules: (tc.parentCardinalityRules ?? []).filter((_, i) => i !== idx),
              })
            ),
        });
      });

      if (tc.lifecycleChain?.steps?.length) {
        const flow = tc.lifecycleChain.steps
          .map((s) => `${s.minCount === s.maxCount ? s.minCount : `${s.minCount}–${s.maxCount}`}× ${s.name || 'Step'}`)
          .join(' → ');
        const matchIdx = invariants.findIndex(
          (inv) => inv.type === 'LIFECYCLE_ORDER' && sameTbl(inv.table, fq, label, t.id.name)
        );
        const firstOv = tc.lifecycleChain.steps[0]?.columnOverrides
          ? Object.entries(tc.lifecycleChain.steps[0].columnOverrides)[0]
          : undefined;
        out.push({
          id: `${fq}::lifecycle`,
          tableKey: fq,
          configKey,
          tableLabel: label,
          sectionId: 'lifecycle',
          category: BUSINESS_RULE_GUIDES.lifecycle.shortBadge,
          badgeColor: 'teal',
          summary: `Ordered timeline (${tc.lifecycleChain.steps.length} steps)`,
          detail: flow,
          confirmDeleteLabel: `Remove all ${tc.lifecycleChain.steps.length} lifecycle steps on ${label}?`,
          verified: matchIdx >= 0,
          onToggleVerify: () =>
            toggleInvariant(matchIdx, () => ({
              name: `Verify lifecycle on ${t.id.name}`,
              type: 'LIFECYCLE_ORDER',
              table: fq,
              orderByColumn: tc.lifecycleChain?.sequenceColumn,
              monotonicDateColumn: tc.lifecycleChain?.dateColumn,
              firstMatchExpression:
                firstOv && firstOv[1].constantValue != null
                  ? `#row['${firstOv[0]}'] == '${firstOv[1].constantValue}'`
                  : undefined,
            })),
          onDelete: () =>
            deleteWithUndo(
              `Removed Ordered Lifecycle (${tc.lifecycleChain!.steps.length} steps) on ${label}`,
              makeUpdatedConfig({ lifecycleChain: undefined })
            ),
        });
      }

      (tc.siblingSplits ?? []).forEach((s, idx) => {
        const matchIdx = invariants.findIndex(
          (inv) =>
            inv.type === 'SIBLING_SUM' &&
            sameTbl(inv.table, fq, label, t.id.name) &&
            inv.sumColumn?.toLowerCase() === s.column.toLowerCase()
        );
        out.push({
          id: `${fq}::split::${idx}`,
          tableKey: fq,
          configKey,
          tableLabel: label,
          sectionId: 'splits',
          category: s.mode === 'BALANCED_PAIRS' ? 'Debits = Credits' : BUSINESS_RULE_GUIDES.splits.shortBadge,
          badgeColor: 'violet',
          summary: s.name || `Split on ${s.column}`,
          detail:
            s.mode === 'BALANCED_PAIRS'
              ? `SUM(DEBIT) == SUM(CREDIT) on ${s.column}`
              : `SUM(${s.column}) = ${s.targetTotalExpression ? formatSpelToPlainEnglish(s.targetTotalExpression) : s.targetTotal} per parent`,
          verified: matchIdx >= 0,
          onToggleVerify:
            s.mode !== 'BALANCED_PAIRS' && (s.targetTotal != null || s.targetTotalExpression)
              ? () =>
                  toggleInvariant(matchIdx, () => ({
                    name: `Verify: ${s.name || `${s.column} split`}`,
                    type: 'SIBLING_SUM',
                    table: fq,
                    sumColumn: s.column,
                    expectedTotal: s.targetTotal,
                    expectedTotalExpression: s.targetTotalExpression,
                    tolerance: 0,
                  }))
              : undefined,
          onDelete: () =>
            deleteWithUndo(
              `Removed "${s.name || `Split on ${s.column}`}" on ${label}`,
              makeUpdatedConfig({
                siblingSplits: (tc.siblingSplits ?? []).filter((_, i) => i !== idx),
              })
            ),
        });
      });

      (tc.exclusiveGroups ?? []).forEach((eg, idx) => {
        const matchIdx = invariants.findIndex(
          (inv) => inv.type === 'EXCLUSIVE_GROUP' && sameTbl(inv.table, fq, label, t.id.name)
        );
        out.push({
          id: `${fq}::xor::${idx}`,
          tableKey: fq,
          configKey,
          tableLabel: label,
          sectionId: 'xor',
          category: BUSINESS_RULE_GUIDES.xor.shortBadge,
          badgeColor: 'orange',
          summary: eg.name || 'Mutually exclusive columns',
          detail: `${eg.required !== false ? 'Exactly 1' : 'At most 1'} of [${eg.columns.join(' OR ')}] populated`,
          verified: matchIdx >= 0,
          onToggleVerify: () =>
            toggleInvariant(matchIdx, () => ({
              name: `Verify: ${eg.name || `XOR (${eg.columns.join(' / ')})`}`,
              type: 'EXCLUSIVE_GROUP',
              table: fq,
              columns: eg.columns,
              required: eg.required !== false,
            })),
          onDelete: () =>
            deleteWithUndo(
              `Removed "${eg.name || 'XOR rule'}" on ${label}`,
              makeUpdatedConfig({
                exclusiveGroups: (tc.exclusiveGroups ?? []).filter((_, i) => i !== idx),
              })
            ),
        });
      });

      (tc.logicalUniqueKeys ?? []).forEach((luk, idx) => {
        const matchIdx = invariants.findIndex(
          (inv) => inv.type === 'LOGICAL_UNIQUE' && sameTbl(inv.table, fq, label, t.id.name)
        );
        out.push({
          id: `${fq}::uniq::${idx}`,
          tableKey: fq,
          configKey,
          tableLabel: label,
          sectionId: 'unique',
          category: BUSINESS_RULE_GUIDES.unique.shortBadge,
          badgeColor: 'cyan',
          summary: luk.name || `Unique (${luk.columns.join(', ')})`,
          detail: `Unique (${luk.columns.join(', ')})${luk.where ? ` when ${formatSpelToPlainEnglish(luk.where)}` : ''}`,
          verified: matchIdx >= 0,
          onToggleVerify: () =>
            toggleInvariant(matchIdx, () => ({
              name: `Verify: ${luk.name || `Unique (${luk.columns.join(', ')})`}`,
              type: 'LOGICAL_UNIQUE',
              table: fq,
              columns: luk.columns,
              when: luk.where,
            })),
          onDelete: () =>
            deleteWithUndo(
              `Removed "${luk.name || 'Conditional Unique'}" on ${label}`,
              makeUpdatedConfig({
                logicalUniqueKeys: (tc.logicalUniqueKeys ?? []).filter((_, i) => i !== idx),
              })
            ),
        });
      });

      (tc.rowInvariants ?? []).forEach((ri, idx) => {
        const matchIdx = invariants.findIndex(
          (inv) =>
            inv.type === 'ROW_PREDICATE' &&
            sameTbl(inv.table, fq, label, t.id.name) &&
            inv.expression?.trim() === ri.expression?.trim()
        );
        out.push({
          id: `${fq}::row::${idx}`,
          tableKey: fq,
          configKey,
          tableLabel: label,
          sectionId: 'row-rules',
          category: BUSINESS_RULE_GUIDES['row-rules'].shortBadge,
          badgeColor: 'pink',
          summary: ri.name || 'Row condition',
          detail: formatSpelToPlainEnglish(ri.expression),
          verified: matchIdx >= 0,
          onToggleVerify: () =>
            toggleInvariant(matchIdx, () => ({
              name: `Verify: ${ri.name || 'Row check'}`,
              type: 'ROW_PREDICATE',
              table: fq,
              expression: ri.expression,
            })),
          onDelete: () =>
            deleteWithUndo(
              `Removed "${ri.name || 'Row check'}" on ${label}`,
              makeUpdatedConfig({
                rowInvariants: (tc.rowInvariants ?? []).filter((_, i) => i !== idx),
              })
            ),
        });
      });

      if (tc.stateMachine?.states?.length) {
        const sm = tc.stateMachine;
        const matchIdx = invariants.findIndex(
          (inv) => inv.type === 'STATE_MACHINE' && sameTbl(inv.table, fq, label, t.id.name)
        );
        const statePreview = sm.states.slice(0, 4).map((s) => s.name).join(' → ') + (sm.states.length > 4 ? ' …' : '');
        out.push({
          id: `${fq}::sm`,
          tableKey: fq,
          configKey,
          tableLabel: label,
          sectionId: 'state-machine',
          category: BUSINESS_RULE_GUIDES['state-machine'].shortBadge,
          badgeColor: 'lime',
          summary: sm.name || `Branching workflow (${sm.states.length} states)`,
          detail: `Starts at ${sm.initialState} · ${statePreview}`,
          confirmDeleteLabel: `Remove State Machine (${sm.states.length} states) on ${label}?`,
          verified: matchIdx >= 0,
          onToggleVerify: () =>
            toggleInvariant(matchIdx, () => ({
              name: `Verify state machine on ${t.id.name}`,
              type: 'STATE_MACHINE',
              table: fq,
              stateColumn: sm.stateColumn,
              orderByColumn: sm.sequenceColumn,
              monotonicDateColumn: sm.dateColumn,
              initialState: sm.initialState,
            })),
          onDelete: () =>
            deleteWithUndo(
              `Removed State Machine (${sm.states.length} states) on ${label}`,
              makeUpdatedConfig({ stateMachine: undefined })
            ),
        });
      }

      (tc.scopedForeignKeys ?? []).forEach((sfk, idx) => {
        const matchIdx = invariants.findIndex(
          (inv) =>
            inv.type === 'SCOPED_FK' &&
            sameTbl(inv.table, fq, label, t.id.name) &&
            inv.localColumn?.toLowerCase() === sfk.localColumn.toLowerCase()
        );
        out.push({
          id: `${fq}::sfk::${idx}`,
          tableKey: fq,
          configKey,
          tableLabel: label,
          sectionId: 'scoped-fk',
          category: BUSINESS_RULE_GUIDES['scoped-fk'].shortBadge,
          badgeColor: 'grape',
          summary: sfk.name || `${sfk.fkColumns.join(', ')} matches ${sfk.localColumn}`,
          detail: `FK [${sfk.fkColumns.join(', ')}] requires parent.${sfk.matchColumn} = ${sfk.localColumn}`,
          verified: matchIdx >= 0,
          onToggleVerify: () =>
            toggleInvariant(matchIdx, () => ({
              name: `Verify: ${sfk.name || `${sfk.fkColumns.join(', ')} tenant scope`}`,
              type: 'SCOPED_FK',
              table: fq,
              fkColumns: sfk.fkColumns,
              matchColumn: sfk.matchColumn,
              localColumn: sfk.localColumn,
            })),
          onDelete: () =>
            deleteWithUndo(
              `Removed "${sfk.name || 'Same-Owner FK'}" on ${label}`,
              makeUpdatedConfig({
                scopedForeignKeys: (tc.scopedForeignKeys ?? []).filter((_, i) => i !== idx),
              })
            ),
        });
      });

      (tc.nonOverlappingRanges ?? []).forEach((nr, idx) => {
        const matchIdx = invariants.findIndex(
          (inv) =>
            inv.type === 'NON_OVERLAPPING_RANGE' &&
            sameTbl(inv.table, fq, label, t.id.name) &&
            inv.startColumn?.toLowerCase() === nr.startColumn.toLowerCase()
        );
        out.push({
          id: `${fq}::nr::${idx}`,
          tableKey: fq,
          configKey,
          tableLabel: label,
          sectionId: 'intervals',
          category: BUSINESS_RULE_GUIDES.intervals.shortBadge,
          badgeColor: 'yellow',
          summary: nr.name || `No overlap on ${nr.startColumn}..${nr.endColumn}`,
          detail: `[${nr.startColumn} .. ${nr.endColumn}] · ${nr.contiguous ? 'contiguous (zero gap)' : `max ${nr.maxConcurrent ?? 1} concurrent`}${nr.partitionColumns?.length ? ` per (${nr.partitionColumns.join(', ')})` : ''}`,
          verified: matchIdx >= 0,
          onToggleVerify: () =>
            toggleInvariant(matchIdx, () => ({
              name: `Verify: ${nr.name || `${nr.startColumn}..${nr.endColumn} no overlap`}`,
              type: 'NON_OVERLAPPING_RANGE',
              table: fq,
              columns: nr.partitionColumns,
              startColumn: nr.startColumn,
              endColumn: nr.endColumn,
              maxConcurrent: nr.maxConcurrent ?? 1,
            })),
          onDelete: () =>
            deleteWithUndo(
              `Removed "${nr.name || 'Non-Overlapping Dates'}" on ${label}`,
              makeUpdatedConfig({
                nonOverlappingRanges: (tc.nonOverlappingRanges ?? []).filter((_, i) => i !== idx),
              })
            ),
        });
      });

      (tc.linkedColumns ?? []).forEach((lc, idx) => {
        const pairSummary = (lc.correlations ?? [])
          .map((p) => `${p.columnA} ↔ ${p.columnB} (${p.r >= 0 ? '+' : ''}${p.r.toFixed(2)})`)
          .join(', ');
        out.push({
          id: `${fq}::linked::${idx}`,
          tableKey: fq,
          configKey,
          tableLabel: label,
          sectionId: 'linked-columns',
          category: BUSINESS_RULE_GUIDES['linked-columns'].shortBadge,
          badgeColor: 'indigo',
          summary: lc.name || `Linked: ${lc.columns.join(', ')}`,
          detail:
            pairSummary ||
            ((lc.withinParentConsistency ?? 0) > 0
              ? `Repeat-parent consistency ${Math.round((lc.withinParentConsistency ?? 0) * 100)}%`
              : `Columns: ${lc.columns.join(', ')}`),
          verified: true,
          onDelete: () =>
            deleteWithUndo(
              `Removed "${lc.name || 'Linked Columns'}" on ${label}`,
              makeUpdatedConfig({
                linkedColumns: (tc.linkedColumns ?? []).filter((_, i) => i !== idx),
              })
            ),
        });
      });

      (tc.nullGroups ?? []).forEach((ng, idx) => {
        out.push({
          id: `${fq}::nullgroup::${idx}`,
          tableKey: fq,
          configKey,
          tableLabel: label,
          sectionId: 'null-groups',
          category: BUSINESS_RULE_GUIDES['null-groups'].shortBadge,
          badgeColor: 'gray',
          summary: ng.name || `Blank together: ${ng.columns.join(', ')}`,
          detail: ng.when
            ? `When ${formatSpelToPlainEnglish(ng.when)} → [${ng.columns.join(', ')}] all NULL (${Math.round((ng.nullRate ?? 1) * 100)}%)`
            : `[${ng.columns.join(', ')}] all NULL together ${Math.round((ng.nullRate ?? 0.3) * 100)}% of rows`,
          verified: true,
          onDelete: () =>
            deleteWithUndo(
              `Removed "${ng.name || 'Blank Together'}" on ${label}`,
              makeUpdatedConfig({
                nullGroups: (tc.nullGroups ?? []).filter((_, i) => i !== idx),
              })
            ),
        });
      });

      (tc.timeSeriesDrifts ?? []).forEach((ts, idx) => {
        const phi = ts.autocorrelation ?? 0.85;
        out.push({
          id: `${fq}::tsdrift::${idx}`,
          tableKey: fq,
          configKey,
          tableLabel: label,
          sectionId: 'time-series',
          category: BUSINESS_RULE_GUIDES['time-series'].shortBadge,
          badgeColor: 'cyan',
          summary: ts.name || `${ts.column} drift`,
          detail: `${phi >= 0.999 ? 'Random walk' : `AR(1) φ=${phi.toFixed(2)}`} on ${ts.column} per ${ts.partitionBy || 'driving parent'}`,
          verified: true,
          onDelete: () =>
            deleteWithUndo(
              `Removed "${ts.name || 'Time-Series Drift'}" on ${label}`,
              makeUpdatedConfig({
                timeSeriesDrifts: (tc.timeSeriesDrifts ?? []).filter((_, i) => i !== idx),
              })
            ),
        });
      });

      (tc.categoricalDependencies ?? []).forEach((cd, idx) => {
        out.push({
          id: `${fq}::catdep::${idx}`,
          tableKey: fq,
          configKey,
          tableLabel: label,
          sectionId: 'cat-deps',
          category: BUSINESS_RULE_GUIDES['cat-deps'].shortBadge,
          badgeColor: 'grape',
          summary: cd.name || `${cd.givenColumns.join(' + ')} → ${cd.targetColumn}`,
          detail: `${Object.keys(cd.distributions ?? {}).length} weighted rule(s) driving ${cd.targetColumn}`,
          verified: true,
          onDelete: () =>
            deleteWithUndo(
              `Removed "${cd.name || 'Conditional Category'}" on ${label}`,
              makeUpdatedConfig({
                categoricalDependencies: (tc.categoricalDependencies ?? []).filter((_, i) => i !== idx),
              })
            ),
        });
      });

      if (tc.selfRefHierarchy) {
        out.push({
          id: `${fq}::tree`,
          tableKey: fq,
          configKey,
          tableLabel: label,
          sectionId: 'hierarchy',
          category: BUSINESS_RULE_GUIDES.hierarchy.shortBadge,
          badgeColor: 'blue',
          summary: `Max depth ≤ ${tc.selfRefHierarchy.maxDepth ?? 5}`,
          detail: `Acyclic self-referencing tree (root chance ${Math.round((tc.selfRefHierarchy.rootRate ?? 0.1) * 100)}%)`,
          verified: true,
          onDelete: () =>
            deleteWithUndo(
              `Removed Tree Hierarchy limit on ${label}`,
              makeUpdatedConfig({ selfRefHierarchy: undefined })
            ),
        });
      }
    }
    return out;
  }, [schema.tables, config, onConfigChange]);

  function openWizard(kind: WizardRuleKind) {
    setWizardKind(kind);
    const defaultTable =
      kind === 'cardinality' || kind === 'lifecycle' || kind === 'state-machine' || kind === 'split'
        ? childTables[0] ? formatTableId(childTables[0].id) : null
        : kind === 'scoped-fk'
          ? (multiParentTables[0] ?? childTables[0]) ? formatTableId((multiParentTables[0] ?? childTables[0]).id) : null
          : kind === 'intervals'
            ? (multiDateTables[0] ?? schema.tables[0]) ? formatTableId((multiDateTables[0] ?? schema.tables[0]).id) : null
            : schema.tables[0] ? formatTableId(schema.tables[0].id) : null;
    setSelectedTableKey(defaultTable);
    setRuleName('');
    setCondWhen('');
    setMultiCols([]);
    setWizSfkFkCol(null);
    setWizSfkMatchCol(null);
    setWizSfkLocalCol(null);
    setWizSfkFallback('NULL_IF_NULLABLE');
    setWizNrStartCol(null);
    setWizNrEndCol(null);
    setWizNrContiguous(false);
    setWizNrMaxConc(1);
    setAutoVerify(true);
    setWizardOpen(true);
  }

  function patchTable(tableKey: string, updater: (prev: TableConfig) => TableConfig, newInvariant?: BusinessInvariantConfig) {
    const prevTables = config.tables ?? {};
    const existing = prevTables[tableKey] ?? { mode: 'GENERATE', columns: {} };
    const updatedTables = { ...prevTables, [tableKey]: updater(existing) };
    const nextInvariants = newInvariant ? [...(config.invariants ?? []), newInvariant] : config.invariants;
    onConfigChange({ ...config, tables: updatedTables, invariants: nextInvariants });
  }

  function handleWizardSave() {
    if (!selectedTableKey || !activeTableDef) return;
    const parentKey = drivingParentDef ? formatTableId(drivingParentDef.id) : undefined;

    if (wizardKind === 'cardinality') {
      const min = Number(minCount) || 0;
      const max = Math.max(min, Number(maxCount) || 0);
      const name = ruleName.trim() || `${activeTableDef.id.name}: ${min}–${max} rows`;
      const inv: BusinessInvariantConfig | undefined =
        autoVerify && parentKey
          ? {
              name: `Verify: ${name}`,
              type: 'PARENT_CHILD_CARDINALITY',
              table: parentKey,
              childTable: selectedTableKey,
              when: condWhen ? condWhen.replace(/#parent\[/g, '#row[') : undefined,
              minCount: min,
              maxCount: max,
            }
          : undefined;
      patchTable(
        selectedTableKey,
        (prev) => ({
          ...prev,
          parentTable: prev.parentTable || parentKey,
          parentCardinalityRules: [
            ...(prev.parentCardinalityRules ?? []),
            { name, when: condWhen.trim() || undefined, minPerParent: min, maxPerParent: max },
          ],
        }),
        inv
      );
    } else if (wizardKind === 'lifecycle') {
      const steps = [
        {
          name: step1Val || 'Start',
          minCount: 1,
          maxCount: 1,
          dayGapMin: 0,
          dayGapMax: 0,
          columnOverrides: typeCol && step1Val ? { [typeCol]: { type: 'CONSTANT' as const, constantValue: step1Val } } : undefined,
        },
        ...(step2Val.trim()
          ? [
              {
                name: step2Val,
                minCount: 0,
                maxCount: 3,
                dayGapMin: 15,
                dayGapMax: 90,
                columnOverrides: typeCol ? { [typeCol]: { type: 'CONSTANT' as const, constantValue: step2Val } } : undefined,
              },
            ]
          : []),
        ...(step3Val.trim()
          ? [
              {
                name: step3Val,
                minCount: 0,
                maxCount: 1,
                probability: 0.35,
                dayGapMin: 15,
                dayGapMax: 120,
                columnOverrides: typeCol ? { [typeCol]: { type: 'CONSTANT' as const, constantValue: step3Val } } : undefined,
              },
            ]
          : []),
      ];
      const inv: BusinessInvariantConfig | undefined =
        autoVerify
          ? {
              name: `Verify lifecycle on ${activeTableDef.id.name}`,
              type: 'LIFECYCLE_ORDER',
              table: selectedTableKey,
              orderByColumn: seqCol || undefined,
              monotonicDateColumn: dateCol || undefined,
              firstMatchExpression: typeCol && step1Val ? `#row['${typeCol}'] == '${step1Val}'` : undefined,
            }
          : undefined;
      patchTable(
        selectedTableKey,
        (prev) => ({
          ...prev,
          parentTable: prev.parentTable || parentKey,
          lifecycleChain: {
            parentTable: parentKey,
            sequenceColumn: seqCol || undefined,
            dateColumn: dateCol || undefined,
            anchorDateExpression: anchorCol ? `#parent['${anchorCol}']` : undefined,
            businessDaysOnly: true,
            steps,
          },
        }),
        inv
      );
    } else if (wizardKind === 'split' && splitCol) {
      const tot = Number(splitTotal) || 100;
      const name = ruleName.trim() || `${splitCol} sums to ${tot}`;
      const inv: BusinessInvariantConfig | undefined =
        autoVerify && splitMode === 'PARTITION'
          ? {
              name: `Verify: ${name}`,
              type: 'SIBLING_SUM',
              table: selectedTableKey,
              sumColumn: splitCol,
              expectedTotal: tot,
              tolerance: 0,
            }
          : undefined;
      patchTable(
        selectedTableKey,
        (prev) => ({
          ...prev,
          parentTable: prev.parentTable || parentKey,
          minPerParent: prev.minPerParent ?? 1,
          maxPerParent: prev.maxPerParent ?? 4,
          siblingSplits: [
            ...(prev.siblingSplits ?? []),
            { name, column: splitCol, mode: splitMode, targetTotal: splitMode === 'PARTITION' ? tot : undefined, scale: 2 },
          ],
        }),
        inv
      );
    } else if (wizardKind === 'xor' && multiCols.length >= 2) {
      const name = ruleName.trim() || `XOR (${multiCols.join(' / ')})`;
      const inv: BusinessInvariantConfig | undefined = autoVerify
        ? {
            name: `Verify: ${name}`,
            type: 'EXCLUSIVE_GROUP',
            table: selectedTableKey,
            columns: multiCols,
            required: xorRequired,
          }
        : undefined;
      patchTable(
        selectedTableKey,
        (prev) => ({
          ...prev,
          exclusiveGroups: [...(prev.exclusiveGroups ?? []), { name, columns: multiCols, required: xorRequired }],
        }),
        inv
      );
    } else if (wizardKind === 'unique' && multiCols.length >= 1) {
      const name = ruleName.trim() || `Unique (${multiCols.join(', ')})`;
      const inv: BusinessInvariantConfig | undefined = autoVerify
        ? {
            name: `Verify: ${name}`,
            type: 'LOGICAL_UNIQUE',
            table: selectedTableKey,
            columns: multiCols,
            when: condWhen.trim() || undefined,
          }
        : undefined;
      patchTable(
        selectedTableKey,
        (prev) => ({
          ...prev,
          logicalUniqueKeys: [...(prev.logicalUniqueKeys ?? []), { name, columns: multiCols, where: condWhen.trim() || undefined }],
        }),
        inv
      );
    } else if (wizardKind === 'state-machine' && typeCol) {
      const sInit = wizSmInit.trim() || 'SUBMITTED';
      const sMid = wizSmMid.trim() || 'IN_REVIEW';
      const sAcc = wizSmAccept.trim() || 'APPROVED';
      const sRej = wizSmReject.trim() || 'REJECTED';
      const inv: BusinessInvariantConfig | undefined = autoVerify
        ? {
            name: `Verify state machine on ${activeTableDef.id.name}`,
            type: 'STATE_MACHINE',
            table: selectedTableKey,
            stateColumn: typeCol,
            orderByColumn: seqCol || undefined,
            monotonicDateColumn: dateCol || undefined,
            initialState: sInit,
          }
        : undefined;
      patchTable(
        selectedTableKey,
        (prev) => ({
          ...prev,
          parentTable: prev.parentTable || parentKey,
          stateMachine: {
            name: ruleName.trim() || `${activeTableDef.id.name} State Machine`,
            parentTable: parentKey,
            stateColumn: typeCol,
            sequenceColumn: seqCol || undefined,
            dateColumn: dateCol || undefined,
            anchorDateExpression: anchorCol ? `#parent['${anchorCol}']` : undefined,
            businessDaysOnly: true,
            initialState: sInit,
            maxTransitions: 12,
            maxVisitsPerState: 2,
            states: [
              { name: sInit, dayGapMin: 0, dayGapMax: 0, transitions: [{ to: sMid, weight: 100 }] },
              { name: sMid, dayGapMin: 1, dayGapMax: 5, transitions: [{ to: sAcc, weight: 70 }, { to: sRej, weight: 30 }] },
              { name: sAcc, terminal: true, dayGapMin: 1, dayGapMax: 3, transitions: [] },
              { name: sRej, terminal: true, dayGapMin: 1, dayGapMax: 3, transitions: [] },
            ],
          },
        }),
        inv
      );
    } else if (wizardKind === 'scoped-fk' && wizSfkFkCol && wizSfkMatchCol && wizSfkLocalCol) {
      const matchedFk = externalParentFks.find((fk) => fk.sourceColumns[0] === wizSfkFkCol);
      const fkCols = matchedFk ? matchedFk.sourceColumns : [wizSfkFkCol];
      const name = ruleName.trim() || `${wizSfkFkCol} matches ${wizSfkLocalCol}`;
      const inv: BusinessInvariantConfig | undefined = autoVerify
        ? {
            name: `Verify: ${name}`,
            type: 'SCOPED_FK',
            table: selectedTableKey,
            fkColumns: fkCols,
            matchColumn: wizSfkMatchCol,
            localColumn: wizSfkLocalCol,
          }
        : undefined;
      patchTable(
        selectedTableKey,
        (prev) => ({
          ...prev,
          scopedForeignKeys: [
            ...(prev.scopedForeignKeys ?? []),
            {
              name,
              fkColumns: fkCols,
              matchColumn: wizSfkMatchCol,
              localColumn: wizSfkLocalCol,
              fallbackPolicy: wizSfkFallback,
            },
          ],
        }),
        inv
      );
    } else if (wizardKind === 'intervals' && wizNrStartCol && wizNrEndCol && wizNrStartCol !== wizNrEndCol) {
      const dMin = Math.max(0, Number(wizNrDurMin) || 0);
      const dMax = Math.max(dMin, Number(wizNrDurMax) || dMin);
      const maxConc = Math.max(1, Number(wizNrMaxConc) || 1);
      const name = ruleName.trim() || `No overlap on ${wizNrStartCol}..${wizNrEndCol}`;
      const inv: BusinessInvariantConfig | undefined = autoVerify
        ? {
            name: `Verify: ${name}`,
            type: 'NON_OVERLAPPING_RANGE',
            table: selectedTableKey,
            columns: multiCols.length > 0 ? multiCols : undefined,
            startColumn: wizNrStartCol,
            endColumn: wizNrEndCol,
            maxConcurrent: maxConc,
          }
        : undefined;
      patchTable(
        selectedTableKey,
        (prev) => ({
          ...prev,
          nonOverlappingRanges: [
            ...(prev.nonOverlappingRanges ?? []),
            {
              name,
              parentTable: parentKey,
              partitionColumns: multiCols.length > 0 ? multiCols : undefined,
              startColumn: wizNrStartCol,
              endColumn: wizNrEndCol,
              anchorDateExpression: anchorCol ? `#parent['${anchorCol}']` : undefined,
              minDurationDays: dMin,
              maxDurationDays: dMax,
              minGapDays: wizNrContiguous ? 0 : 1,
              maxGapDays: wizNrContiguous ? 0 : 14,
              contiguous: wizNrContiguous || undefined,
              maxConcurrent: maxConc,
            },
          ],
        }),
        inv
      );
    }
    setWizardOpen(false);
  }

  async function handleSave() {
    setSaving(true);
    try {
      await onSaveConfig(config);
    } finally {
      setSaving(false);
    }
  }

  return (
    <Stack gap="md">
      {/* Header */}
      <Card withBorder padding="md">
        <Group justify="space-between" wrap="wrap" gap="sm">
          <div>
            <Group gap="xs">
              <ThemeIcon variant="light" color="indigo" size="md">
                <ShieldCheck size={16} />
              </ThemeIcon>
              <Title order={4}>Business Rules &amp; Lifecycles</Title>
              <Badge variant="light" color="indigo">
                {summaries.length} active rule{summaries.length === 1 ? '' : 's'}
              </Badge>
            </Group>
            <Text size="xs" c="dimmed" mt={4}>
              Define the real-world rules that don&apos;t exist in SQL DDL — in one place. SDG generates 100% legal data
              on the first pass and automatically verifies <strong>0 violations</strong> in every Quality Report.
            </Text>
          </div>
          {canEdit && (
            <Group gap="xs">
              {isDirty && (
                <Button size="xs" variant="default" leftSection={<RotateCcw size={13} />} onClick={onRevertConfig}>
                  Revert
                </Button>
              )}
              <Button size="xs" leftSection={<Save size={13} />} loading={saving} disabled={!isDirty} onClick={handleSave}>
                Save Changes
              </Button>
            </Group>
          )}
        </Group>
      </Card>

      {/* Guided Quick-Add Cards (Pick what you want to enforce in plain English) */}
      {canEdit && (
        <div>
          <Text size="xs" fw={700} c="dimmed" tt="uppercase" mb="xs">
            Add a New Business Rule — Choose a Pattern
          </Text>
          <SimpleGrid cols={{ base: 1, sm: 2, lg: 4 }} spacing="xs">
            <Card withBorder padding="sm" style={{ cursor: 'pointer' }} onClick={() => openWizard('cardinality')}>
              <Group justify="space-between" align="flex-start" wrap="nowrap" gap={6} mb={4}>
                <Group gap="xs" wrap="nowrap">
                  <ThemeIcon size="sm" variant="light" color="indigo"><GitBranch size={13} /></ThemeIcon>
                  <Text size="xs" fw={700}>{BUSINESS_RULE_GUIDES.cardinality.title}</Text>
                </Group>
                <RuleExamplePopover ruleId="cardinality" />
              </Group>
              <Text size="11px" c="dimmed">
                Vary child rows by parent value (e.g., Enterprise → 3–6 seats, Solo → 0).
              </Text>
            </Card>
            <Card withBorder padding="sm" style={{ cursor: 'pointer' }} onClick={() => openWizard('lifecycle')}>
              <Group justify="space-between" align="flex-start" wrap="nowrap" gap={6} mb={4}>
                <Group gap="xs" wrap="nowrap">
                  <ThemeIcon size="sm" variant="light" color="teal"><Workflow size={13} /></ThemeIcon>
                  <Text size="xs" fw={700}>{BUSINESS_RULE_GUIDES.lifecycle.title}</Text>
                </Group>
                <RuleExamplePopover ruleId="lifecycle" />
              </Group>
              <Text size="11px" c="dimmed">
                Linear step-by-step events with increasing dates (e.g., Created → Upgraded → Closed).
              </Text>
            </Card>
            <Card withBorder padding="sm" style={{ cursor: 'pointer' }} onClick={() => openWizard('state-machine')}>
              <Group justify="space-between" align="flex-start" wrap="nowrap" gap={6} mb={4}>
                <Group gap="xs" wrap="nowrap">
                  <ThemeIcon size="sm" variant="light" color="lime"><GitFork size={13} /></ThemeIcon>
                  <Text size="xs" fw={700}>{BUSINESS_RULE_GUIDES['state-machine'].title}</Text>
                </Group>
                <RuleExamplePopover ruleId="state-machine" />
              </Group>
              <Text size="11px" c="dimmed">
                Statuses that fork or loop back (e.g., Submitted → Review → Approved / Rejected → Appealed).
              </Text>
            </Card>
            <Card withBorder padding="sm" style={{ cursor: 'pointer' }} onClick={() => openWizard('split')}>
              <Group justify="space-between" align="flex-start" wrap="nowrap" gap={6} mb={4}>
                <Group gap="xs" wrap="nowrap">
                  <ThemeIcon size="sm" variant="light" color="violet"><Percent size={13} /></ThemeIcon>
                  <Text size="xs" fw={700}>{BUSINESS_RULE_GUIDES.splits.title}</Text>
                </Group>
                <RuleExamplePopover ruleId="splits" />
              </Group>
              <Text size="11px" c="dimmed">
                Make sibling rows sum to 100.00%, match a parent total, or keep Debits == Credits.
              </Text>
            </Card>
            <Card withBorder padding="sm" style={{ cursor: 'pointer' }} onClick={() => openWizard('scoped-fk')}>
              <Group justify="space-between" align="flex-start" wrap="nowrap" gap={6} mb={4}>
                <Group gap="xs" wrap="nowrap">
                  <ThemeIcon size="sm" variant="light" color="grape"><Link2 size={13} /></ThemeIcon>
                  <Text size="xs" fw={700}>{BUSINESS_RULE_GUIDES['scoped-fk'].title}</Text>
                </Group>
                <RuleExamplePopover ruleId="scoped-fk" />
              </Group>
              <Text size="11px" c="dimmed">
                Don&apos;t mix customers — restrict a FK so it only picks records with the same owner (e.g. same org_id).
              </Text>
            </Card>
            <Card withBorder padding="sm" style={{ cursor: 'pointer' }} onClick={() => openWizard('intervals')}>
              <Group justify="space-between" align="flex-start" wrap="nowrap" gap={6} mb={4}>
                <Group gap="xs" wrap="nowrap">
                  <ThemeIcon size="sm" variant="light" color="yellow"><Calendar size={13} /></ThemeIcon>
                  <Text size="xs" fw={700}>{BUSINESS_RULE_GUIDES.intervals.title}</Text>
                </Group>
                <RuleExamplePopover ruleId="intervals" />
              </Group>
              <Text size="11px" c="dimmed">
                Conflict-free room bookings, shifts, or back-to-back effective-date windows with capacity limits.
              </Text>
            </Card>
            <Card withBorder padding="sm" style={{ cursor: 'pointer' }} onClick={() => openWizard('xor')}>
              <Group justify="space-between" align="flex-start" wrap="nowrap" gap={6} mb={4}>
                <Group gap="xs" wrap="nowrap">
                  <ThemeIcon size="sm" variant="light" color="orange"><Split size={13} /></ThemeIcon>
                  <Text size="xs" fw={700}>{BUSINESS_RULE_GUIDES.xor.title}</Text>
                </Group>
                <RuleExamplePopover ruleId="xor" />
              </Group>
              <Text size="11px" c="dimmed">
                Fill only 1 column per row and leave the rest NULL (e.g., Bank Account OR Card).
              </Text>
            </Card>
            <Card withBorder padding="sm" style={{ cursor: 'pointer' }} onClick={() => openWizard('unique')}>
              <Group justify="space-between" align="flex-start" wrap="nowrap" gap={6} mb={4}>
                <Group gap="xs" wrap="nowrap">
                  <ThemeIcon size="sm" variant="light" color="cyan"><KeyRound size={13} /></ThemeIcon>
                  <Text size="xs" fw={700}>{BUSINESS_RULE_GUIDES.unique.title}</Text>
                </Group>
                <RuleExamplePopover ruleId="unique" />
              </Group>
              <Text size="11px" c="dimmed">
                Prevent duplicate combinations — across all rows or only under a filter (e.g., 1 ACTIVE per org).
              </Text>
            </Card>
            <Card
              withBorder
              padding="sm"
              style={{ cursor: 'pointer' }}
              onClick={() => {
                const eligible =
                  schema.tables.find(
                    (t) =>
                      t.columns.filter((c) =>
                        ['INTEGER', 'BIGINT', 'DECIMAL', 'DOUBLE', 'DATE', 'TIMESTAMP'].includes(c.logicalType)
                      ).length >= 2
                  ) ?? schema.tables[0];
                if (eligible) {
                  setDrawerTarget({ tableKey: formatTableId(eligible.id), sectionId: 'linked-columns' });
                }
              }}
            >
              <Group justify="space-between" align="flex-start" wrap="nowrap" gap={6} mb={4}>
                <Group gap="xs" wrap="nowrap">
                  <ThemeIcon size="sm" variant="light" color="indigo"><Link2 size={13} /></ThemeIcon>
                  <Text size="xs" fw={700}>{BUSINESS_RULE_GUIDES['linked-columns'].title}</Text>
                </Group>
                <RuleExamplePopover ruleId="linked-columns" />
              </Group>
              <Text size="11px" c="dimmed">
                Link numeric or date curves together (same table or parent → child, e.g., income ↔ order amount).
              </Text>
            </Card>
            <Card
              withBorder
              padding="sm"
              style={{ cursor: 'pointer' }}
              onClick={() => {
                const eligible =
                  schema.tables.find((t) => t.columns.filter((c) => c.nullable).length >= 2) ?? schema.tables[0];
                if (eligible) {
                  setDrawerTarget({ tableKey: formatTableId(eligible.id), sectionId: 'null-groups' });
                }
              }}
            >
              <Group justify="space-between" align="flex-start" wrap="nowrap" gap={6} mb={4}>
                <Group gap="xs" wrap="nowrap">
                  <ThemeIcon size="sm" variant="light" color="gray"><EyeOff size={13} /></ThemeIcon>
                  <Text size="xs" fw={700}>{BUSINESS_RULE_GUIDES['null-groups'].title}</Text>
                </Group>
                <RuleExamplePopover ruleId="null-groups" />
              </Group>
              <Text size="11px" c="dimmed">
                Keep optional columns all NULL together or all filled together (e.g., shipping fields when PENDING).
              </Text>
            </Card>
            <Card
              withBorder
              padding="sm"
              style={{ cursor: 'pointer' }}
              onClick={() => {
                const eligible =
                  schema.tables.find((t) =>
                    t.columns.some((c) => ['INTEGER', 'BIGINT', 'DECIMAL', 'DOUBLE'].includes(c.logicalType))
                  ) ?? schema.tables[0];
                if (eligible) {
                  setDrawerTarget({ tableKey: formatTableId(eligible.id), sectionId: 'time-series' });
                }
              }}
            >
              <Group justify="space-between" align="flex-start" wrap="nowrap" gap={6} mb={4}>
                <Group gap="xs" wrap="nowrap">
                  <ThemeIcon size="sm" variant="light" color="cyan"><TrendingUp size={13} /></ThemeIcon>
                  <Text size="xs" fw={700}>{BUSINESS_RULE_GUIDES['time-series'].title}</Text>
                </Group>
                <RuleExamplePopover ruleId="time-series" />
              </Group>
              <Text size="11px" c="dimmed">
                Evolve balances, MRR, or metrics smoothly across rows per entity via AR(1) or random walk.
              </Text>
            </Card>
            <Card
              withBorder
              padding="sm"
              style={{ cursor: 'pointer' }}
              onClick={() => {
                const eligible = schema.tables.find((t) => t.columns.length >= 2) ?? schema.tables[0];
                if (eligible) {
                  setDrawerTarget({ tableKey: formatTableId(eligible.id), sectionId: 'cat-deps' });
                }
              }}
            >
              <Group justify="space-between" align="flex-start" wrap="nowrap" gap={6} mb={4}>
                <Group gap="xs" wrap="nowrap">
                  <ThemeIcon size="sm" variant="light" color="grape"><ListTree size={13} /></ThemeIcon>
                  <Text size="xs" fw={700}>{BUSINESS_RULE_GUIDES['cat-deps'].title}</Text>
                </Group>
                <RuleExamplePopover ruleId="cat-deps" />
              </Group>
              <Text size="11px" c="dimmed">
                Pick weighted category outcomes from other columns or parent attributes (e.g., country + plan → billing).
              </Text>
            </Card>
          </SimpleGrid>
        </div>
      )}

      {/* All Active Rules Across All Tables */}
      <Card withBorder padding="md">
        <Group justify="space-between" mb="sm">
          <Group gap="xs">
            <Sparkles size={15} color="var(--mantine-color-indigo-6)" />
            <Title order={5}>All Configured Business Rules Across Project ({summaries.length})</Title>
          </Group>
          <Badge variant="light" color="teal">
            {(config.invariants ?? []).length} Quality-Report verification checks enabled
          </Badge>
        </Group>

        {summaries.length === 0 ? (
          <Alert variant="light" color="gray">
            <Text size="xs">
              No cross-table business rules configured yet. Click any of the 8 pattern cards above to create one in seconds.
            </Text>
          </Alert>
        ) : (
          <Table striped highlightOnHover withTableBorder fz="xs">
            <Table.Thead>
              <Table.Tr>
                <Table.Th>Table</Table.Th>
                <Table.Th>Rule Pattern</Table.Th>
                <Table.Th>What It Does</Table.Th>
                <Table.Th w={118}>Quality Check</Table.Th>
                <Table.Th w={170} />
              </Table.Tr>
            </Table.Thead>
            <Table.Tbody>
              {summaries.map((s) => (
                <Table.Tr key={s.id}>
                  <Table.Td ff="monospace" fw={600}>{s.tableLabel}</Table.Td>
                  <Table.Td>
                    <Badge size="xs" variant="light" color={s.badgeColor}>{s.category}</Badge>
                  </Table.Td>
                  <Table.Td>
                    <Text size="xs" fw={500}>{s.summary}</Text>
                    <Text size="11px" c="dimmed">{s.detail}</Text>
                  </Table.Td>
                  <Table.Td>
                    {s.onToggleVerify && canEdit ? (
                      <Tooltip label={s.verified ? 'Verified in Quality Reports (click to disable)' : 'Click to attach Quality Report verification check'}>
                        <Switch
                          size="xs"
                          color="teal"
                          checked={s.verified}
                          label={s.verified ? 'Verified' : 'Off'}
                          onChange={() => s.onToggleVerify?.()}
                        />
                      </Tooltip>
                    ) : (
                      <Tooltip
                        label={
                          s.verified
                            ? ['linked-columns', 'null-groups', 'time-series', 'cat-deps'].includes(s.sectionId)
                              ? 'Automatically measured in Quality Report → Statistical Fidelity'
                              : 'Automatically enforced during generation'
                            : 'No check attached'
                        }
                      >
                        <Badge size="xs" variant="light" color={s.verified ? 'teal' : 'gray'}>
                          {s.verified ? 'Built-in ✓' : '—'}
                        </Badge>
                      </Tooltip>
                    )}
                  </Table.Td>
                  <Table.Td>
                    <Group gap={4} justify="flex-end" wrap="nowrap">
                      <Button
                        size="compact-xs"
                        variant="light"
                        color="indigo"
                        leftSection={<Pencil size={11} />}
                        onClick={() => setDrawerTarget({ tableKey: s.tableKey, sectionId: s.sectionId })}
                      >
                        Edit Rule
                      </Button>
                      <Tooltip label="Open full table editor">
                        <ActionIcon
                          size="xs"
                          variant="subtle"
                          color="gray"
                          onClick={() => onJumpToTable(s.tableKey, s.sectionId)}
                          aria-label="Open full table editor"
                        >
                          <ExternalLink size={12} />
                        </ActionIcon>
                      </Tooltip>
                      {canEdit && (
                        s.confirmDeleteLabel ? (
                          <Popover
                            opened={confirmDeleteId === s.id}
                            onChange={(o) => setConfirmDeleteId(o ? s.id : null)}
                            position="bottom-end"
                            withArrow
                            shadow="md"
                          >
                            <Popover.Target>
                              <Tooltip label="Delete this rule">
                                <ActionIcon size="xs" variant="subtle" color="red" onClick={() => setConfirmDeleteId(s.id)}>
                                  <Trash2 size={13} />
                                </ActionIcon>
                              </Tooltip>
                            </Popover.Target>
                            <Popover.Dropdown p="xs">
                              <Stack gap={6}>
                                <Text size="xs" fw={600}>{s.confirmDeleteLabel}</Text>
                                <Group justify="flex-end" gap={6}>
                                  <Button size="compact-xs" variant="default" onClick={() => setConfirmDeleteId(null)}>
                                    Cancel
                                  </Button>
                                  <Button
                                    size="compact-xs"
                                    color="red"
                                    onClick={() => {
                                      setConfirmDeleteId(null);
                                      s.onDelete();
                                    }}
                                  >
                                    Delete
                                  </Button>
                                </Group>
                              </Stack>
                            </Popover.Dropdown>
                          </Popover>
                        ) : (
                          <Tooltip label="Delete this rule">
                            <ActionIcon size="xs" variant="subtle" color="red" onClick={s.onDelete}>
                              <Trash2 size={13} />
                            </ActionIcon>
                          </Tooltip>
                        )
                      )}
                    </Group>
                  </Table.Td>
                </Table.Tr>
              ))}
            </Table.Tbody>
          </Table>
        )}
      </Card>

      {/* Guided Rule Creation Modal */}
      <Modal
        opened={wizardOpen}
        onClose={() => setWizardOpen(false)}
        title={
          <Group gap="xs">
            <Plus size={16} />
            <Text fw={700} size="sm">
              New Rule: {BUSINESS_RULE_GUIDES[(wizardKind === 'split' ? 'splits' : wizardKind) as RuleGuideId].title}
            </Text>
            <RuleExamplePopover ruleId={(wizardKind === 'split' ? 'splits' : wizardKind) as RuleGuideId} size="sm" />
          </Group>
        }
        size="lg"
      >
        <Stack gap="sm">
          <Select
            size="xs"
            label={
              wizardKind === 'cardinality' || wizardKind === 'lifecycle' || wizardKind === 'state-machine' || wizardKind === 'split'
                ? '1. Which child table should this rule apply to?'
                : '1. Which table should this rule apply to?'
            }
            data={wizardTableOptions}
            value={selectedTableKey}
            onChange={(v) => {
              setSelectedTableKey(v);
              setCondWhen('');
              setMultiCols([]);
              setSplitCol(null);
              setSeqCol(null);
              setDateCol(null);
              setTypeCol(null);
            }}
          />

          {drivingParentDef && (wizardKind === 'cardinality' || wizardKind === 'lifecycle' || wizardKind === 'state-machine' || wizardKind === 'split') && (
            <Text size="xs" c="dimmed">
              Linked parent table: <Code>{formatSqlTableName(drivingParentDef.id)}</Code>
            </Text>
          )}

          <TextInput
            size="xs"
            label="Rule Name (optional)"
            placeholder="e.g. Enterprise plan gets 3-6 seats"
            value={ruleName}
            onChange={(e) => setRuleName(e.currentTarget.value)}
          />

          {wizardKind === 'cardinality' && (
            <>
              <VisualConditionBuilder
                variable="parent"
                columns={parentColOptions}
                parentSources={wizardParentSources}
                value={condWhen}
                onChange={setCondWhen}
                label="2. When parent row matches"
              />
              <SimpleGrid cols={2}>
                <NumberInput size="xs" label="3. Minimum child rows per parent" min={0} value={minCount} onChange={setMinCount} />
                <NumberInput size="xs" label="Maximum child rows per parent" min={0} value={maxCount} onChange={setMaxCount} />
              </SimpleGrid>
            </>
          )}

          {wizardKind === 'lifecycle' && (
            <>
              <SimpleGrid cols={2}>
                <Select size="xs" label="Sequence # Column (opt)" clearable data={tableColOptions} value={seqCol} onChange={setSeqCol} />
                <Select size="xs" label="Event Date Column (opt)" clearable data={dateColOptions} value={dateCol} onChange={setDateCol} />
                <Select size="xs" label="Start Anchor Date on Parent (opt)" clearable data={parentDateColOptions} value={anchorCol} onChange={setAnchorCol} />
                <Select size="xs" label="Event Type / Status Column" clearable data={tableColOptions} value={typeCol} onChange={setTypeCol} />
              </SimpleGrid>
              <SimpleGrid cols={3}>
                <TextInput size="xs" label="Step 1 (Always 1st)" value={step1Val} onChange={(e) => setStep1Val(e.currentTarget.value)} />
                <TextInput size="xs" label="Step 2 (0–3×, opt)" value={step2Val} onChange={(e) => setStep2Val(e.currentTarget.value)} />
                <TextInput size="xs" label="Step 3 (Final, opt)" value={step3Val} onChange={(e) => setStep3Val(e.currentTarget.value)} />
              </SimpleGrid>
            </>
          )}

          {wizardKind === 'split' && (
            <SimpleGrid cols={3}>
              <Select size="xs" label="Number Column to Split" data={numericColOptions} value={splitCol} onChange={setSplitCol} />
              <Select
                size="xs"
                label="How Should Numbers Add Up?"
                data={[
                  { value: 'PARTITION', label: 'Split to Exact Total (e.g. 100%)' },
                  { value: 'BALANCED_PAIRS', label: 'Double-Entry Balance (Debits = Credits)' },
                ]}
                value={splitMode}
                onChange={(v) => setSplitMode((v as 'PARTITION' | 'BALANCED_PAIRS') || 'PARTITION')}
              />
              <NumberInput size="xs" label="Exact Total per Parent" value={splitTotal} onChange={setSplitTotal} disabled={splitMode === 'BALANCED_PAIRS'} />
            </SimpleGrid>
          )}

          {wizardKind === 'xor' && (
            <>
              <MultiSelect size="xs" label="Nullable Columns to Choose Between (pick 2+)" data={nullableColOptions} value={multiCols} onChange={setMultiCols} />
              <Switch size="xs" label="Must Fill Exactly One (Required — leave Off to allow all NULL sometimes)" checked={xorRequired} onChange={(e) => setXorRequired(e.currentTarget.checked)} />
            </>
          )}

          {wizardKind === 'unique' && (
            <>
              <MultiSelect size="xs" label="Columns That Cannot Repeat Together" data={tableColOptions} value={multiCols} onChange={setMultiCols} />
              <VisualConditionBuilder
                variable="row"
                columns={tableColOptions}
                value={condWhen}
                onChange={setCondWhen}
                label="Only Apply When Row Matches (leave blank for all rows)"
                placeholderValue="e.g. ACTIVE"
              />
            </>
          )}

          {wizardKind === 'state-machine' && (
            <>
              <SimpleGrid cols={2}>
                <Select size="xs" label="Status Column" data={tableColOptions} value={typeCol} onChange={setTypeCol} />
                <Select size="xs" label="Sequence # Column (opt)" clearable data={tableColOptions} value={seqCol} onChange={setSeqCol} />
                <Select size="xs" label="Event Date Column (opt)" clearable data={dateColOptions} value={dateCol} onChange={setDateCol} />
                <Select size="xs" label="Start Dates From Parent (opt)" clearable data={parentDateColOptions} value={anchorCol} onChange={setAnchorCol} />
              </SimpleGrid>
              <SimpleGrid cols={4}>
                <TextInput size="xs" label="Starting Status" value={wizSmInit} onChange={(e) => setWizSmInit(e.currentTarget.value)} />
                <TextInput size="xs" label="Middle / Review Status" value={wizSmMid} onChange={(e) => setWizSmMid(e.currentTarget.value)} />
                <TextInput size="xs" label="Outcome A (70%, End)" value={wizSmAccept} onChange={(e) => setWizSmAccept(e.currentTarget.value)} />
                <TextInput size="xs" label="Outcome B (30%, End)" value={wizSmReject} onChange={(e) => setWizSmReject(e.currentTarget.value)} />
              </SimpleGrid>
              <Text size="11px" c="dimmed">
                Creates a starter 4-status branching flow you can customize with appeal loops, weights, and parent guards via <strong>Edit Rule</strong>.
              </Text>
            </>
          )}

          {wizardKind === 'scoped-fk' && (
            <SimpleGrid cols={2}>
              <Select
                size="xs"
                label="Foreign Key Column to Restrict"
                data={externalParentFks.map((fk) => ({
                  value: fk.sourceColumns[0],
                  label: `${fk.sourceColumns.join(', ')} → ${fk.targetTable.name}`,
                }))}
                value={wizSfkFkCol}
                onChange={(v) => {
                  setWizSfkFkCol(v);
                  setWizSfkMatchCol(null);
                }}
              />
              <Select
                size="xs"
                label="Owner Column on Target Table"
                data={wizScopedTargetCols}
                value={wizSfkMatchCol}
                onChange={setWizSfkMatchCol}
                disabled={!wizSfkFkCol}
              />
              <Select size="xs" label="Matching Owner Column on This Table" data={tableColOptions} value={wizSfkLocalCol} onChange={setWizSfkLocalCol} />
              <Select
                size="xs"
                label="If Owner Has No Matching Record"
                data={[
                  { value: 'NULL_IF_NULLABLE', label: 'Leave NULL (if nullable)' },
                  { value: 'ANY_PARENT', label: 'Fallback to any parent' },
                  { value: 'ERROR', label: 'Fail run strictly' },
                ]}
                value={wizSfkFallback}
                onChange={(v) => setWizSfkFallback((v as ScopedFkFallbackPolicy) || 'NULL_IF_NULLABLE')}
              />
            </SimpleGrid>
          )}

          {wizardKind === 'intervals' && (
            <>
              <SimpleGrid cols={2}>
                <Select size="xs" label="Start Date Column" data={dateColOptions} value={wizNrStartCol} onChange={setWizNrStartCol} />
                <Select size="xs" label="End Date Column" data={dateColOptions} value={wizNrEndCol} onChange={setWizNrEndCol} />
                <MultiSelect size="xs" label="No Overlap Per (opt — blank = per parent)" data={tableColOptions} value={multiCols} onChange={setMultiCols} />
                <Select size="xs" label="Earliest Start Date on Parent (opt)" clearable data={parentDateColOptions} value={anchorCol} onChange={setAnchorCol} />
              </SimpleGrid>
              <SimpleGrid cols={3}>
                <NumberInput size="xs" label="Min Duration (days)" min={0} value={wizNrDurMin} onChange={setWizNrDurMin} />
                <NumberInput size="xs" label="Max Duration (days)" min={0} value={wizNrDurMax} onChange={setWizNrDurMax} />
                <NumberInput size="xs" label="Max Allowed at Same Time" min={1} max={100} value={wizNrMaxConc} onChange={setWizNrMaxConc} />
              </SimpleGrid>
              <Switch size="xs" label="Back-to-back (no gap days — next starts right after previous ends)" checked={wizNrContiguous} onChange={(e) => setWizNrContiguous(e.currentTarget.checked)} />
            </>
          )}

          <Divider />
          <Switch
            size="xs"
            checked={autoVerify}
            onChange={(e) => setAutoVerify(e.currentTarget.checked)}
            label="Automatically verify 0 violations in Quality Report (no need to add a second check!)"
          />
          <Group justify="flex-end">
            <Button size="xs" variant="default" onClick={() => setWizardOpen(false)}>Cancel</Button>
            <Button size="xs" leftSection={<Plus size={13} />} onClick={handleWizardSave} disabled={!selectedTableKey}>
              Create Business Rule
            </Button>
          </Group>
        </Stack>
      </Modal>

      {/* Slide-over Rule Editor Drawer — edit any table's rules without leaving the overview! */}
      {(() => {
        const drawerTableDef = drawerTarget ? tableByKey.get(drawerTarget.tableKey) ?? null : null;
        const drawerLabel = drawerTableDef ? formatSqlTableName(drawerTableDef.id) : '';
        const drawerConfigKey = drawerTableDef
          ? config.tables?.[drawerTarget!.tableKey]
            ? drawerTarget!.tableKey
            : config.tables?.[drawerLabel]
              ? drawerLabel
              : config.tables?.[drawerTableDef.id.name]
                ? drawerTableDef.id.name
                : drawerTarget!.tableKey
          : '';
        const drawerTableCfg: TableConfig = (drawerConfigKey ? config.tables?.[drawerConfigKey] : undefined) ?? {
          mode: 'GENERATE',
          columns: {},
        };

        return (
          <Drawer
            opened={Boolean(drawerTarget && drawerTableDef)}
            onClose={() => setDrawerTarget(null)}
            position="right"
            size="xl"
            title={
              drawerTableDef ? (
                <Group justify="space-between" gap="sm" wrap="wrap" style={{ width: '100%' }}>
                  <Group gap="xs">
                    <ThemeIcon size="sm" variant="light" color="indigo">
                      <ShieldCheck size={14} />
                    </ThemeIcon>
                    {drawerTarget &&
                    ['linked-columns', 'null-groups', 'time-series', 'cat-deps'].includes(drawerTarget.sectionId) ? (
                      <Select
                        size="xs"
                        w={220}
                        aria-label="Target table"
                        data={schema.tables.map((t) => ({
                          value: formatTableId(t.id),
                          label: formatSqlTableName(t.id),
                        }))}
                        value={drawerTarget.tableKey}
                        onChange={(v) => v && setDrawerTarget({ tableKey: v, sectionId: drawerTarget.sectionId })}
                        searchable
                      />
                    ) : (
                      <Text fw={700} size="sm">
                        {drawerLabel}
                      </Text>
                    )}
                    <Badge size="xs" variant="light" color="indigo">
                      Business Rules
                    </Badge>
                  </Group>
                  <Button
                    size="compact-xs"
                    variant="subtle"
                    color="indigo"
                    rightSection={<ArrowRight size={12} />}
                    onClick={() => {
                      const target = drawerTarget!;
                      setDrawerTarget(null);
                      onJumpToTable(target.tableKey, target.sectionId);
                    }}
                  >
                    Open Full Table
                  </Button>
                </Group>
              ) : null
            }
            styles={{ title: { flex: 1 } }}
          >
            {drawerTableDef && drawerTarget && (
              <BusinessRulesPanel
                key={`${drawerTarget.tableKey}::${drawerTarget.sectionId}`}
                workspace={workspace}
                projectConfig={config}
                table={drawerTableDef}
                allTables={schema.tables}
                tableConfig={drawerTableCfg}
                canEdit={canEdit}
                focusSection={drawerTarget.sectionId}
                onUpdateTableConfig={(patch) => {
                  onConfigChange({
                    ...config,
                    tables: {
                      ...(config.tables ?? {}),
                      [drawerConfigKey]: { ...drawerTableCfg, ...patch },
                    },
                  });
                }}
                onAddInvariant={(inv) =>
                  onConfigChange({ ...config, invariants: [...(config.invariants ?? []), inv] })
                }
                onJumpToTable={(targetKey) => {
                  setDrawerTarget({ tableKey: targetKey, sectionId: 'cardinality' });
                }}
              />
            )}
          </Drawer>
        );
      })()}
    </Stack>
  );
}
