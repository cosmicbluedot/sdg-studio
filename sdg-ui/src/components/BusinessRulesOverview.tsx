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
  ExternalLink,
  GitBranch,
  KeyRound,
  Pencil,
  Percent,
  Plus,
  RotateCcw,
  Save,
  ShieldCheck,
  Sparkles,
  Split,
  Trash2,
  Workflow,
} from 'lucide-react';
import {
  formatSqlTableName,
  formatTableId,
  type BusinessInvariantConfig,
  type ProjectConfig,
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

type WizardRuleKind = 'cardinality' | 'lifecycle' | 'split' | 'xor' | 'unique';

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
    total += (tc.siblingSplits ?? []).length;
    total += (tc.exclusiveGroups ?? []).length;
    total += (tc.logicalUniqueKeys ?? []).length;
    total += (tc.rowInvariants ?? []).length;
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

  const tableByKey = useMemo(() => {
    const map = new Map<string, TableDef>();
    for (const t of schema.tables) map.set(formatTableId(t.id), t);
    return map;
  }, [schema.tables]);

  const childTables = useMemo(
    () => schema.tables.filter((t) => t.foreignKeys.some((fk) => formatTableId(fk.targetTable) !== formatTableId(t.id))),
    [schema.tables]
  );

  const wizardTableOptions = useMemo(() => {
    const list =
      wizardKind === 'cardinality' || wizardKind === 'lifecycle' || wizardKind === 'split'
        ? childTables
        : schema.tables;
    return list.map((t) => ({ value: formatTableId(t.id), label: formatSqlTableName(t.id) }));
  }, [wizardKind, childTables, schema.tables]);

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
          category: 'Conditional Child Count',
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
          category: 'Ordered Lifecycle',
          badgeColor: 'teal',
          summary: `Ordered sequence (${tc.lifecycleChain.steps.length} steps)`,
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
          category: s.mode === 'BALANCED_PAIRS' ? 'Double-Entry Balance' : 'Exact Total Split',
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
          category: 'Either / Or (XOR)',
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
          category: 'Conditional Unique',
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
          category: 'Row Check',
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

      if (tc.selfRefHierarchy) {
        out.push({
          id: `${fq}::tree`,
          tableKey: fq,
          configKey,
          tableLabel: label,
          sectionId: 'hierarchy',
          category: 'Tree Hierarchy',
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
      kind === 'cardinality' || kind === 'lifecycle' || kind === 'split'
        ? childTables[0] ? formatTableId(childTables[0].id) : null
        : schema.tables[0] ? formatTableId(schema.tables[0].id) : null;
    setSelectedTableKey(defaultTable);
    setRuleName('');
    setCondWhen('');
    setMultiCols([]);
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
          <SimpleGrid cols={{ base: 1, sm: 2, lg: 5 }} spacing="xs">
            <Card withBorder padding="sm" style={{ cursor: 'pointer' }} onClick={() => openWizard('cardinality')}>
              <Group gap="xs" mb={4}>
                <ThemeIcon size="sm" variant="light" color="indigo"><GitBranch size={13} /></ThemeIcon>
                <Text size="xs" fw={700}>Conditional Count</Text>
              </Group>
              <Text size="11px" c="dimmed">
                Vary child rows by parent value (e.g., Enterprise → 3–6 seats, Solo → 0).
              </Text>
            </Card>
            <Card withBorder padding="sm" style={{ cursor: 'pointer' }} onClick={() => openWizard('lifecycle')}>
              <Group gap="xs" mb={4}>
                <ThemeIcon size="sm" variant="light" color="teal"><Workflow size={13} /></ThemeIcon>
                <Text size="xs" fw={700}>Ordered Lifecycle</Text>
              </Group>
              <Text size="11px" c="dimmed">
                Step-by-step events with increasing dates (e.g., Created → Upgraded → Closed).
              </Text>
            </Card>
            <Card withBorder padding="sm" style={{ cursor: 'pointer' }} onClick={() => openWizard('split')}>
              <Group gap="xs" mb={4}>
                <ThemeIcon size="sm" variant="light" color="violet"><Percent size={13} /></ThemeIcon>
                <Text size="xs" fw={700}>Exact 100% Split</Text>
              </Group>
              <Text size="11px" c="dimmed">
                Make sibling rows sum to 100.00% or balance Debits == Credits.
              </Text>
            </Card>
            <Card withBorder padding="sm" style={{ cursor: 'pointer' }} onClick={() => openWizard('xor')}>
              <Group gap="xs" mb={4}>
                <ThemeIcon size="sm" variant="light" color="orange"><Split size={13} /></ThemeIcon>
                <Text size="xs" fw={700}>Either / Or (XOR)</Text>
              </Group>
              <Text size="11px" c="dimmed">
                Populate exactly 1 column and NULL the rest (e.g., Bank Account OR Card).
              </Text>
            </Card>
            <Card withBorder padding="sm" style={{ cursor: 'pointer' }} onClick={() => openWizard('unique')}>
              <Group gap="xs" mb={4}>
                <ThemeIcon size="sm" variant="light" color="cyan"><KeyRound size={13} /></ThemeIcon>
                <Text size="xs" fw={700}>Conditional Unique</Text>
              </Group>
              <Text size="11px" c="dimmed">
                Prevent duplicates under a filter (e.g., at most 1 ACTIVE row per key).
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
              No cross-table business rules configured yet. Click any of the 5 pattern cards above to create one in seconds.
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
                      <Badge size="xs" variant="light" color={s.verified ? 'teal' : 'gray'}>
                        {s.verified ? 'Built-in ✓' : '—'}
                      </Badge>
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
              {wizardKind === 'cardinality' && 'New Conditional Child Count Rule'}
              {wizardKind === 'lifecycle' && 'New Ordered Lifecycle Chain'}
              {wizardKind === 'split' && 'New Exact Sibling Split Rule'}
              {wizardKind === 'xor' && 'New Either / Or (XOR) Rule'}
              {wizardKind === 'unique' && 'New Conditional Unique Key'}
            </Text>
          </Group>
        }
        size="lg"
      >
        <Stack gap="sm">
          <Select
            size="xs"
            label={
              wizardKind === 'cardinality' || wizardKind === 'lifecycle' || wizardKind === 'split'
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

          {drivingParentDef && (wizardKind === 'cardinality' || wizardKind === 'lifecycle' || wizardKind === 'split') && (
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
              <Select size="xs" label="Numeric Column" data={numericColOptions} value={splitCol} onChange={setSplitCol} />
              <Select
                size="xs"
                label="Split Behavior"
                data={[
                  { value: 'PARTITION', label: 'Split to Exact Total (e.g. 100%)' },
                  { value: 'BALANCED_PAIRS', label: 'Double-Entry Balance (Debits = Credits)' },
                ]}
                value={splitMode}
                onChange={(v) => setSplitMode((v as 'PARTITION' | 'BALANCED_PAIRS') || 'PARTITION')}
              />
              <NumberInput size="xs" label="Target Total per Parent" value={splitTotal} onChange={setSplitTotal} disabled={splitMode === 'BALANCED_PAIRS'} />
            </SimpleGrid>
          )}

          {wizardKind === 'xor' && (
            <>
              <MultiSelect size="xs" label="Nullable Columns (pick 2 or more)" data={nullableColOptions} value={multiCols} onChange={setMultiCols} />
              <Switch size="xs" label="Required (exactly 1 column must be non-NULL on every row)" checked={xorRequired} onChange={(e) => setXorRequired(e.currentTarget.checked)} />
            </>
          )}

          {wizardKind === 'unique' && (
            <>
              <MultiSelect size="xs" label="Columns that must be unique together" data={tableColOptions} value={multiCols} onChange={setMultiCols} />
              <VisualConditionBuilder
                variable="row"
                columns={tableColOptions}
                value={condWhen}
                onChange={setCondWhen}
                label="Optional filter (only enforce uniqueness when...)"
                placeholderValue="e.g. ACTIVE"
              />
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
                    <Text fw={700} size="sm">
                      {drawerLabel}
                    </Text>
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
