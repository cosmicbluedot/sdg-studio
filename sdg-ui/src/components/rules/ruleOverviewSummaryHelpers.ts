import type { ProjectConfig, TableConfig } from '../../types';
import { RULE_GUIDE_META } from '../RuleExamplePopover';
import { formatSpelToPlainEnglish } from '../VisualConditionBuilder';
import type { RuleRowSummary } from './ruleOverviewSummaries';

export function sameTbl(a?: string, fq?: string, label?: string, name?: string): boolean {
  if (!a) return false;
  const n = a.toLowerCase();
  return n === fq?.toLowerCase() || n === label?.toLowerCase() || n === name?.toLowerCase();
}

export interface AppendAdvancedSummariesParams {
  tc: TableConfig;
  fq: string;
  configKey: string;
  label: string;
  makeUpdatedConfig: (patch: Partial<TableConfig>) => ProjectConfig;
  onDeleteWithUndo: (desc: string, nextConfig: ProjectConfig) => void;
  out: RuleRowSummary[];
}

export function appendAdvancedRuleSummaries({
  tc,
  fq,
  configKey,
  label,
  makeUpdatedConfig,
  onDeleteWithUndo,
  out,
}: AppendAdvancedSummariesParams): void {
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
