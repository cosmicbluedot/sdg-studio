import type { ProjectConfig } from '../types';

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
    total += (tc.stateAccumulators ?? []).length;
    total += (tc.dagEdges ?? []).length;
    total += (tc.polymorphicForeignKeys ?? []).length;
    if (tc.selfRefHierarchy != null) total += 1;
  }
  return total;
}

/**
 * Semantic badge color for RBAC roles mapped strictly onto the 4-role + neutral palette.
 */
export function roleBadgeColor(role?: string | null): string {
  switch (role) {
    case 'APP_ADMIN':
    case 'PROJECT_ADMIN':
      return 'indigo';
    case 'RUNNER':
      return 'teal';
    default:
      return 'gray';
  }
}
