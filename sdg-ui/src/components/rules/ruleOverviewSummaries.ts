import {
  formatSqlTableName,
  formatTableId,
  type BusinessInvariantConfig,
  type ProjectConfig,
  type TableConfig,
  type TableDef,
} from '../../types';
import type { BusinessRuleSectionId } from '../BusinessRulesPanel';
import { RULE_GUIDE_META } from '../RuleExamplePopover';
import { formatSpelToPlainEnglish } from '../VisualConditionBuilder';

export type WizardRuleKind =
  | 'cardinality'
  | 'lifecycle'
  | 'state-machine'
  | 'split'
  | 'scoped-fk'
  | 'intervals'
  | 'xor'
  | 'unique';

export interface RuleRowSummary {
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

export interface BuildRuleSummariesParams {
  tables: TableDef[];
  config: ProjectConfig;
  onConfigChange: (updated: ProjectConfig) => void;
  onDeleteWithUndo: (desc: string, nextConfig: ProjectConfig) => void;
}

export function resolveTableConfigKey(config: ProjectConfig, fq: string, label: string, name: string): string {
  if (config.tables?.[fq]) return fq;
  if (config.tables?.[label]) return label;
  if (config.tables?.[name]) return name;
  return fq;
}

function sameTbl(a?: string, fq?: string, label?: string, name?: string): boolean {
  if (!a) return false;
  const n = a.toLowerCase();
  return n === fq?.toLowerCase() || n === label?.toLowerCase() || n === name?.toLowerCase();
}

export function buildRuleSummaries({
  tables,
  config,
  onConfigChange,
  onDeleteWithUndo,
}: BuildRuleSummariesParams): RuleRowSummary[] {
  const out: RuleRowSummary[] = [];
  const invariants = config.invariants ?? [];

  const toggleInvariant = (matchIdx: number, factory: () => BusinessInvariantConfig) => {
    if (matchIdx >= 0) {
      onConfigChange({ ...config, invariants: invariants.filter((_, i) => i !== matchIdx) });
    } else {
      onConfigChange({ ...config, invariants: [...invariants, factory()] });
    }
  };

  for (const t of tables) {
    const fq = formatTableId(t.id);
    const label = formatSqlTableName(t.id);
    const configKey = resolveTableConfigKey(config, fq, label, t.id.name);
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
        category: RULE_GUIDE_META.cardinality.shortBadge,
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
          onDeleteWithUndo(
            `Removed "${r.name || 'Conditional child count'}" on ${label}`,
            makeUpdatedConfig({
              parentCardinalityRules: (tc.parentCardinalityRules ?? []).filter((_, i) => i !== idx),
            })
          ),
      });
    });

    if (tc.lifecycleChain?.steps?.length) {
      const lifecycleChain = tc.lifecycleChain;
      const flow = lifecycleChain.steps
        .map((s) => `${s.minCount === s.maxCount ? s.minCount : `${s.minCount}–${s.maxCount}`}× ${s.name || 'Step'}`)
        .join(' → ');
      const matchIdx = invariants.findIndex(
        (inv) => inv.type === 'LIFECYCLE_ORDER' && sameTbl(inv.table, fq, label, t.id.name)
      );
      const firstOv = lifecycleChain.steps[0]?.columnOverrides
        ? Object.entries(lifecycleChain.steps[0].columnOverrides)[0]
        : undefined;
      out.push({
        id: `${fq}::lifecycle`,
        tableKey: fq,
        configKey,
        tableLabel: label,
        sectionId: 'lifecycle',
        category: RULE_GUIDE_META.lifecycle.shortBadge,
        badgeColor: 'teal',
        summary: `Ordered timeline (${lifecycleChain.steps.length} steps)`,
        detail: flow,
        confirmDeleteLabel: `Remove all ${lifecycleChain.steps.length} lifecycle steps on ${label}?`,
        verified: matchIdx >= 0,
        onToggleVerify: () =>
          toggleInvariant(matchIdx, () => ({
            name: `Verify lifecycle on ${t.id.name}`,
            type: 'LIFECYCLE_ORDER',
            table: fq,
            orderByColumn: lifecycleChain.sequenceColumn,
            monotonicDateColumn: lifecycleChain.dateColumn,
            firstMatchExpression:
              firstOv && firstOv[1].constantValue != null
                ? `#row['${firstOv[0]}'] == '${firstOv[1].constantValue}'`
                : undefined,
          })),
        onDelete: () =>
          onDeleteWithUndo(
            `Removed Ordered Lifecycle (${lifecycleChain.steps.length} steps) on ${label}`,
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
        category: s.mode === 'BALANCED_PAIRS' ? 'Debits = Credits' : RULE_GUIDE_META.splits.shortBadge,
        badgeColor: 'gray',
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
          onDeleteWithUndo(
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
        category: RULE_GUIDE_META.xor.shortBadge,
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
          onDeleteWithUndo(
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
        category: RULE_GUIDE_META.unique.shortBadge,
        badgeColor: 'gray',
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
          onDeleteWithUndo(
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
        category: RULE_GUIDE_META['row-rules'].shortBadge,
        badgeColor: 'gray',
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
          onDeleteWithUndo(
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
      const statePreview =
        sm.states
          .slice(0, 4)
          .map((s) => s.name)
          .join(' → ') + (sm.states.length > 4 ? ' …' : '');
      out.push({
        id: `${fq}::sm`,
        tableKey: fq,
        configKey,
        tableLabel: label,
        sectionId: 'state-machine',
        category: RULE_GUIDE_META['state-machine'].shortBadge,
        badgeColor: 'gray',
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
          onDeleteWithUndo(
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
        category: RULE_GUIDE_META['scoped-fk'].shortBadge,
        badgeColor: 'gray',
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
          onDeleteWithUndo(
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
        category: RULE_GUIDE_META.intervals.shortBadge,
        badgeColor: 'orange',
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
          onDeleteWithUndo(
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
        category: RULE_GUIDE_META['linked-columns'].shortBadge,
        badgeColor: 'indigo',
        summary: lc.name || `Linked: ${lc.columns.join(', ')}`,
        detail:
          pairSummary ||
          ((lc.withinParentConsistency ?? 0) > 0
            ? `Repeat-parent consistency ${Math.round((lc.withinParentConsistency ?? 0) * 100)}%`
            : `Columns: ${lc.columns.join(', ')}`),
        verified: true,
        onDelete: () =>
          onDeleteWithUndo(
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
        category: RULE_GUIDE_META['null-groups'].shortBadge,
        badgeColor: 'gray',
        summary: ng.name || `Blank together: ${ng.columns.join(', ')}`,
        detail: ng.when
          ? `When ${formatSpelToPlainEnglish(ng.when)} → [${ng.columns.join(', ')}] all NULL (${Math.round((ng.nullRate ?? 1) * 100)}%)`
          : `[${ng.columns.join(', ')}] all NULL together ${Math.round((ng.nullRate ?? 0.3) * 100)}% of rows`,
        verified: true,
        onDelete: () =>
          onDeleteWithUndo(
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
        category: RULE_GUIDE_META['time-series'].shortBadge,
        badgeColor: 'gray',
        summary: ts.name || `${ts.column} drift`,
        detail: `${phi >= 0.999 ? 'Random walk' : `AR(1) φ=${phi.toFixed(2)}`} on ${ts.column} per ${ts.partitionBy || 'driving parent'}`,
        verified: true,
        onDelete: () =>
          onDeleteWithUndo(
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
        category: RULE_GUIDE_META['cat-deps'].shortBadge,
        badgeColor: 'gray',
        summary: cd.name || `${cd.givenColumns.join(' + ')} → ${cd.targetColumn}`,
        detail: `${Object.keys(cd.distributions ?? {}).length} weighted rule(s) driving ${cd.targetColumn}`,
        verified: true,
        onDelete: () =>
          onDeleteWithUndo(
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
        category: RULE_GUIDE_META.hierarchy.shortBadge,
        badgeColor: 'indigo',
        summary: `Max depth ≤ ${tc.selfRefHierarchy.maxDepth ?? 5}`,
        detail: `Acyclic self-referencing tree (root chance ${Math.round((tc.selfRefHierarchy.rootRate ?? 0.1) * 100)}%)`,
        verified: true,
        onDelete: () =>
          onDeleteWithUndo(
            `Removed Tree Hierarchy limit on ${label}`,
            makeUpdatedConfig({ selfRefHierarchy: undefined })
          ),
      });
    }
  }

  return out;
}
