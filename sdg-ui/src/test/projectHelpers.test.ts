import { describe, expect, it } from 'vitest';
import type { ProjectConfig } from '../types';
import { countProjectBusinessRules, roleBadgeColor } from '../utils/projectHelpers';

describe('projectHelpers', () => {
  it('returns 0 for null or empty configs and sums all rule categories', () => {
    expect(countProjectBusinessRules(null)).toBe(0);
    const cfg: ProjectConfig = {
      name: 'demo',
      dialect: 'POSTGRESQL',
      seed: 1,
      defaultRows: 10,
      edgeCaseRate: 0,
      chunkCommitSize: 1000,
      ddlFiles: [],
      tables: {
        'public.orders': {
          parentCardinalityRules: [{} as never, {} as never],
          lifecycleChain: { steps: [{} as never] } as never,
          stateMachine: { states: [{} as never] } as never,
          rowInvariants: [{} as never],
          selfRefHierarchy: {} as never,
        },
        'public.empty': {},
      },
    };
    expect(countProjectBusinessRules(cfg)).toBe(6);
  });

  it('maps RBAC roles strictly onto the neutral + indigo + teal semantic palette', () => {
    expect(roleBadgeColor('APP_ADMIN')).toBe('indigo');
    expect(roleBadgeColor('PROJECT_ADMIN')).toBe('indigo');
    expect(roleBadgeColor('RUNNER')).toBe('teal');
    expect(roleBadgeColor('EDITOR')).toBe('gray');
    expect(roleBadgeColor('VIEWER')).toBe('gray');
    expect(roleBadgeColor(null)).toBe('gray');
  });
});
