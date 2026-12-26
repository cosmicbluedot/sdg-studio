import { type ForeignKeyDef, formatSqlTableName, formatTableId, type TableConfig, type TableDef } from '../../types';
import type { BusinessRuleSectionId } from '../BusinessRulesPanel';
import { RULE_GUIDE_META, type RuleGuideId } from '../RuleExamplePopover';
import type { ParentColumnSource } from '../VisualConditionBuilder';

export type TableRuleGroup = 'RELATIONAL' | 'WORKFLOWS' | 'CONSTRAINTS' | 'STATISTICAL' | 'HIERARCHY';

export const TABLE_RULE_GROUPS: TableRuleGroup[] = [
  'RELATIONAL',
  'WORKFLOWS',
  'CONSTRAINTS',
  'STATISTICAL',
  'HIERARCHY',
];

export interface TableRuleSectionMeta {
  id: BusinessRuleSectionId;
  guideId: RuleGuideId;
  group: TableRuleGroup;
  color: string;
  summary: string;
}

export const TABLE_RULE_SECTIONS: TableRuleSectionMeta[] = [
  {
    id: 'cardinality',
    guideId: 'cardinality',
    group: 'RELATIONAL',
    color: 'indigo',
    summary: 'Vary child row counts based on parent column values (e.g., Enterprise → 3–6 rows).',
  },
  {
    id: 'splits',
    guideId: 'splits',
    group: 'RELATIONAL',
    color: 'teal',
    summary: 'Split a parent amount or 100% percentage exactly across sibling child rows.',
  },
  {
    id: 'scoped-fk',
    guideId: 'scoped-fk',
    group: 'RELATIONAL',
    color: 'cyan',
    summary: 'Restrict foreign keys to records sharing the same tenant, branch, or owner.',
  },
  {
    id: 'lifecycle',
    guideId: 'lifecycle',
    group: 'WORKFLOWS',
    color: 'violet',
    summary: 'Linear event sequence with increasing dates (CREATED → ACTIVE → CLOSED).',
  },
  {
    id: 'state-machine',
    guideId: 'state-machine',
    group: 'WORKFLOWS',
    color: 'grape',
    summary: 'Branching or looping weighted Markov workflows with terminal states.',
  },
  {
    id: 'intervals',
    guideId: 'intervals',
    group: 'CONSTRAINTS',
    color: 'orange',
    summary: 'Conflict-free bookings, shifts, or non-overlapping effective-date windows.',
  },
  {
    id: 'xor',
    guideId: 'xor',
    group: 'CONSTRAINTS',
    color: 'yellow',
    summary: 'Populate exactly one column in a mutually-exclusive group and keep others NULL.',
  },
  {
    id: 'unique',
    guideId: 'unique',
    group: 'CONSTRAINTS',
    color: 'blue',
    summary: 'Composite logical unique keys across all rows or filtered by a condition.',
  },
  {
    id: 'row-rules',
    guideId: 'row-rules',
    group: 'CONSTRAINTS',
    color: 'teal',
    summary: 'Cross-column row invariants such as END_DATE >= START_DATE or NET <= GROSS.',
  },
  {
    id: 'linked-columns',
    guideId: 'linked-columns',
    group: 'STATISTICAL',
    color: 'indigo',
    summary: 'Correlate numeric or date curves within a table or across parent/child tables.',
  },
  {
    id: 'null-groups',
    guideId: 'null-groups',
    group: 'STATISTICAL',
    color: 'gray',
    summary: 'Keep optional columns all NULL together or all populated together.',
  },
  {
    id: 'time-series',
    guideId: 'time-series',
    group: 'STATISTICAL',
    color: 'gray',
    summary: 'Apply AR(1) autocorrelation or random-walk drift across ordered sequences.',
  },
  {
    id: 'cat-deps',
    guideId: 'cat-deps',
    group: 'STATISTICAL',
    color: 'gray',
    summary: 'Weighted conditional probability tables (CPT) across categorical columns.',
  },
  {
    id: 'hierarchy',
    guideId: 'hierarchy',
    group: 'HIERARCHY',
    color: 'indigo',
    summary: 'Bound self-referencing parent hierarchies to realistic tree depth and root rate.',
  },
  {
    id: 'state-accumulators',
    guideId: 'state-accumulators',
    group: 'RELATIONAL',
    color: 'teal',
    summary: 'Maintain running ledger balances per parent or partition key with min/max bounds.',
  },
  {
    id: 'dag-edges',
    guideId: 'dag-edges',
    group: 'HIERARCHY',
    color: 'indigo',
    summary: 'Enforce acyclic directed graph edges with unique pairs and bounded in/out degrees.',
  },
  {
    id: 'polymorphic-fk',
    guideId: 'polymorphic-fk',
    group: 'RELATIONAL',
    color: 'indigo',
    summary: 'Route discriminator + target_id pairs across multiple parent tables with weights & tenant scope.',
  },
];

export function countRulesBySection(tc: TableConfig): Record<BusinessRuleSectionId, number> {
  return {
    cardinality: tc.parentCardinalityRules?.length ?? 0,
    lifecycle: tc.lifecycleChain?.steps?.length ? 1 : 0,
    'state-machine': tc.stateMachine?.states?.length ? 1 : 0,
    splits: tc.siblingSplits?.length ?? 0,
    'scoped-fk': tc.scopedForeignKeys?.length ?? 0,
    intervals: tc.nonOverlappingRanges?.length ?? 0,
    xor: tc.exclusiveGroups?.length ?? 0,
    unique: tc.logicalUniqueKeys?.length ?? 0,
    'row-rules': tc.rowInvariants?.length ?? 0,
    'linked-columns': tc.linkedColumns?.length ?? 0,
    'null-groups': tc.nullGroups?.length ?? 0,
    'time-series': tc.timeSeriesDrifts?.length ?? 0,
    'cat-deps': tc.categoricalDependencies?.length ?? 0,
    hierarchy: tc.selfRefHierarchy ? 1 : 0,
    'state-accumulators': tc.stateAccumulators?.length ?? 0,
    'dag-edges': tc.dagEdges?.length ?? 0,
    'polymorphic-fk': tc.polymorphicForeignKeys?.length ?? 0,
  };
}

export interface TableEligibilityContext {
  hasParentFks: boolean;
  externalParentFkCount: number;
  hasSelfRefFk: boolean;
  totalColumns: number;
  numericColumnCount: number;
  dateColumnCount: number;
  nullableColumnCount: number;
  counts: Record<BusinessRuleSectionId, number>;
}

/**
 * Returns only the rule sections applicable to this table's actual FKs and column types,
 * while always retaining any section that already has configured rules so users can edit/remove them.
 */
export function computeEligibleTableRuleSections(ctx: TableEligibilityContext): TableRuleSectionMeta[] {
  return TABLE_RULE_SECTIONS.filter((sec) => {
    if (ctx.counts[sec.id] > 0) return true;
    switch (sec.id) {
      case 'cardinality':
      case 'lifecycle':
      case 'state-machine':
      case 'splits':
        return ctx.hasParentFks;
      case 'scoped-fk':
        return ctx.externalParentFkCount >= 2;
      case 'intervals':
        return ctx.dateColumnCount >= 2;
      case 'xor':
        return ctx.nullableColumnCount >= 2;
      case 'unique':
      case 'row-rules':
        return ctx.totalColumns >= 1;
      case 'linked-columns':
        return (
          ctx.numericColumnCount + ctx.dateColumnCount >= 2 ||
          (ctx.hasParentFks && ctx.numericColumnCount + ctx.dateColumnCount >= 1)
        );
      case 'null-groups':
        return ctx.nullableColumnCount >= 2;
      case 'time-series':
        return ctx.numericColumnCount >= 1;
      case 'cat-deps':
        return ctx.totalColumns >= 2;
      case 'hierarchy':
        return ctx.hasSelfRefFk;
      case 'state-accumulators':
        return ctx.numericColumnCount >= 2;
      case 'dag-edges':
      case 'polymorphic-fk':
        return ctx.totalColumns >= 2;
      default:
        return false;
    }
  });
}

export function getTableRuleTitle(sectionId: BusinessRuleSectionId): string {
  const meta = TABLE_RULE_SECTIONS.find((s) => s.id === sectionId);
  return meta ? RULE_GUIDE_META[meta.guideId].title : sectionId;
}

export function buildParentColumnSources(
  externalParentFks: ForeignKeyDef[],
  allTables: TableDef[],
  drivingParentKey: string | null
): ParentColumnSource[] {
  const out: ParentColumnSource[] = [];
  const seen = new Set<string>();
  for (const fk of externalParentFks) {
    const targetFq = formatTableId(fk.targetTable);
    const fkCol = fk.sourceColumns[0] ?? fk.targetTable.name;
    const dedupeKey = `${fkCol}::${targetFq}`;
    if (seen.has(dedupeKey)) continue;
    seen.add(dedupeKey);
    const parentDef = allTables.find((t) => formatTableId(t.id) === targetFq || formatSqlTableName(t.id) === targetFq);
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
  out.sort((a, b) => Number(b.isDriving) - Number(a.isDriving));
  return out;
}
