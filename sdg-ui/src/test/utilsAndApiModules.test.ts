import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api';
import { request, requestWithVersion, withCsrfHeader } from '../api/http';
import type {
  LogicalForeignKeyConfig,
  PiiFinding,
  PrivacySettings,
  ProfileApplyOptions,
  ProjectConfig,
  SaveVendScenarioRequest,
  SchemaDiff,
  StatisticalProfile,
  SubsetConfig,
  ValidationQuickFix,
} from '../types';
import { computeLineDiff } from '../utils/lineDiff';
import { parseRoute } from '../utils/routing';
import { formatSqlType } from '../utils/sqlTypeFormat';

const SAMPLE_CONFIG: ProjectConfig = {
  name: 'shop',
  dialect: 'POSTGRESQL',
  seed: 42,
  defaultRows: 50,
  edgeCaseRate: 0.05,
  chunkCommitSize: 1000,
  ddlFiles: ['schema.sql'],
  tables: {},
};

const SAMPLE_PRIVACY: PrivacySettings = {
  differentialPrivacyEnabled: true,
  epsilon: 1.5,
  kAnonymityThreshold: 5,
  maxEnumCardinality: 50,
  maxSampleRowsPerTable: 1000,
  suppressPiiHistograms: true,
  seed: 42,
};

const SAMPLE_PROFILE_OPTS: ProfileApplyOptions = {
  applyCurves: true,
  applyCategories: true,
  applyNullRates: true,
  applySeasonality: false,
  applyCorrelations: true,
  applyNullGroups: false,
  applyCardinalities: true,
  applyCategoricalDeps: false,
  applyTimeSeries: false,
  applyAutoPii: true,
  applyMaskingPolicy: false,
  overwriteExisting: false,
};

const SAMPLE_SUBSET: SubsetConfig = {
  enabled: true,
  anchorTable: 'CUSTOMERS',
  mode: 'PERCENT',
  percent: 10,
};

function okJson(body: unknown, headers: Record<string, string> = {}) {
  return new Response(JSON.stringify(body), {
    status: 200,
    headers: { 'content-type': 'application/json', ...headers },
  });
}

describe('HTTP helpers & utility edge cases', () => {
  const fetchMock = vi.fn<typeof fetch>();

  beforeEach(() => {
    vi.stubGlobal('fetch', fetchMock);
    fetchMock.mockReset();
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  it('request and requestWithVersion return plain text for non-JSON content types', async () => {
    fetchMock.mockResolvedValueOnce(
      new Response('name: shop\nseed: 42\n', { status: 200, headers: { 'content-type': 'text/plain' } })
    );
    const yaml = await request<string>('/api/v1/projects/shop/config/yaml');
    expect(yaml).toBe('name: shop\nseed: 42\n');

    fetchMock.mockResolvedValueOnce(
      new Response('raw-body', {
        status: 200,
        headers: { 'content-type': 'text/plain', 'X-SDG-Version': '7' },
      })
    );
    const versioned = await requestWithVersion<string>('/api/v1/projects/shop/raw');
    expect(versioned).toEqual({ data: 'raw-body', version: 7 });
  });

  it('withCsrfHeader falls back safely when reading document.cookie throws', () => {
    const spy = vi.spyOn(document, 'cookie', 'get').mockImplementation(() => {
      throw new Error('cookie blocked');
    });
    const init = { method: 'POST', body: '{}' };
    expect(withCsrfHeader(init)).toBe(init);
    spy.mockRestore();
  });

  it('computeLineDiff handles trailing removals and the >2M-cell large-file fallback', () => {
    const trailing = computeLineDiff('a\nb\nc', 'a');
    expect(trailing.removed).toBe(2);
    expect(trailing.added).toBe(0);
    expect(trailing.lines.filter((l) => l.type === 'remove').map((l) => l.text)).toEqual(['b', 'c']);

    const bigBefore = Array.from({ length: 1450 }, (_, i) => `old-${i}`).join('\n');
    const bigAfter = Array.from({ length: 1450 }, (_, i) => `new-${i}`).join('\n');
    const bigDiff = computeLineDiff(bigBefore, bigAfter);
    expect(bigDiff.removed).toBe(1450);
    expect(bigDiff.added).toBe(1450);
    expect(bigDiff.lines).toHaveLength(2900);
  });

  it('parseRoute handles malformed percent encoding and unknown project sub-sections', () => {
    expect(parseRoute('/projects/%E0%A4%A/runs', '')).toEqual({
      ws: '%E0%A4%A',
      section: 'runs',
      fromLegacyHash: false,
    });
    expect(parseRoute('/projects/demo/not-a-section', '')).toEqual({
      ws: 'demo',
      fromLegacyHash: false,
    });
  });

  it('formatSqlType returns empty string when rawSqlType is nullish', () => {
    expect(formatSqlType({ rawSqlType: null, length: 10 })).toBe('');
    expect(formatSqlType({ rawSqlType: undefined, precision: 8, scale: 2 }, { lowercase: true })).toBe('');
  });
});

describe('projectsApi full contract coverage', () => {
  const fetchMock = vi.fn<typeof fetch>();

  beforeEach(() => {
    vi.stubGlobal('fetch', fetchMock);
    fetchMock.mockReset();
  });

  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('covers workspace lifecycle, drivers, data sources, mappings, revisions, DDLs, and live DB endpoints', async () => {
    fetchMock.mockImplementation(async (input) => {
      const url = String(input);
      if (url.endsWith('/config/yaml')) {
        return new Response('name: shop\n', { status: 200, headers: { 'content-type': 'text/plain' } });
      }
      if (url.includes('/projects?limit=200')) {
        return okJson([{ name: 'direct-array' }]);
      }
      if (url.includes('/revisions?limit=200')) {
        return okJson({ data: [{ revNo: 1 }] });
      }
      return okJson({ ok: true }, { 'X-SDG-Version': '3' });
    });

    await api.getMetadata();
    const rawList = await api.listWorkspaces();
    expect(rawList[0].name).toBe('direct-array');
    await api.createWorkspace({ name: 'shop', dialect: 'POSTGRESQL', seed: 1, defaultRows: 10 });
    await api.renameWorkspace('shop 1', 'shop-2');
    await api.cloneWorkspace('shop-2', 'shop-copy');

    const zipFile = new File(['PK'], 'ws.zip', { type: 'application/zip' });
    await api.importWorkspaceZip(zipFile);
    await api.importWorkspaceZip(zipFile, 'custom name');

    await api.listDrivers();
    await api.uploadDriverJar(new File(['jar'], 'pg.jar'));

    await api.addDataSource('shop', { id: 'analytics', name: 'Analytics', dialect: 'MYSQL' });
    await api.removeDataSource('shop', 'analytics/1');
    const mapping: LogicalForeignKeyConfig = {
      name: 'fk_orders_cust',
      sourceTable: 'ORDERS',
      sourceColumns: ['CUST_ID'],
      targetTable: 'CUSTOMERS',
      targetColumns: ['ID'],
    };
    await api.addMapping('shop', mapping);
    await api.removeMapping('shop', 'fk_orders_cust');

    await api.reloadFromDdls('shop');
    await api.getConfig('shop');
    await api.getConfigYaml('shop');
    await api.saveConfigYaml('shop', 'seed: 1\n', 2, 'manual edit');

    const revsPage = await api.listRevisions('shop');
    expect(revsPage).toHaveLength(1);
    fetchMock.mockResolvedValueOnce(okJson([{ revNo: 2 }]));
    const revsArr = await api.listRevisions('shop');
    expect(revsArr[0].revNo).toBe(2);

    await api.getRevision('shop', 2);
    await api.restoreRevision('shop', 2);
    await api.listWorkspaceAudit('shop');
    await api.listWorkspaceAudit('shop', 10);

    const ddlFile = new File(['CREATE TABLE t (id INT);'], 't.sql');
    await api.uploadDdlFile('shop', ddlFile);
    await api.uploadDdlFile('shop', ddlFile, 'ds-1');
    await api.uploadDdlText('shop', 'a.sql', 'CREATE TABLE a (id INT);');
    await api.uploadDdlText('shop', 'b.sql', 'CREATE TABLE b (id INT);', 'ds-1');
    await api.uploadSeedFile('shop', new File(['id\n1\n'], 'seed.csv'));

    await api.testDb({ jdbcUrl: 'jdbc:postgresql://db/app', username: 'u', password: 'p' });
    await api.discoverSchemas({ jdbcUrl: 'jdbc:postgresql://db/app', username: 'u', password: 'p' });
    await api.discoverTables({
      jdbcUrl: 'jdbc:postgresql://db/app',
      username: 'u',
      password: 'p',
      schemas: ['public'],
    });
    await api.resolveTableDependencies({
      jdbcUrl: 'jdbc:postgresql://db/app',
      username: 'u',
      password: 'p',
      selectedTables: ['ORDERS'],
    });
    await api.introspectLiveDb('shop', { jdbcUrl: 'jdbc:postgresql://db/app', username: 'u', password: 'p' });
    await api.profileLiveDb('shop', { jdbcUrl: 'jdbc:postgresql://db/app', username: 'u', password: 'p' });

    await api.suggestSmartRules('shop');
    await api.suggestSmartRules('shop', true);
    await api.validateDraft('shop');
    await api.validateDraft('shop', SAMPLE_CONFIG);

    const fix: ValidationQuickFix = { action: 'SET_NULL_RATE', label: 'Fix', description: 'Fix null', params: {} };
    await api.applyValidationFix('shop', SAMPLE_CONFIG, fix);

    const diff: SchemaDiff = {
      addedTables: [],
      removedTables: [],
      columnChanges: [],
      warnings: [],
      hasChanges: false,
      hasBreakingChanges: false,
    };
    await api.analyzeDriftImpact('shop', diff);
    await api.analyzeDriftImpact('shop', diff, SAMPLE_CONFIG);
    await api.autoHealDrift('shop');
    await api.autoHealDrift('shop', SAMPLE_CONFIG);

    const urls = fetchMock.mock.calls.map(([u]) => String(u));
    expect(urls).toContain('/api/v1/projects/import-zip?name=custom%20name');
    expect(urls).toContain('/api/v1/projects/shop/config/yaml?summary=manual%20edit');
    expect(urls).toContain('/api/v1/projects/shop/ddls?dataSourceId=ds-1');
    expect(urls).toContain('/api/v1/projects/shop/ddls/text?filename=b.sql&dataSourceId=ds-1');
    expect(urls).toContain('/api/v1/projects/shop/suggest-rules?apply=true');
    expect(urls).toContain('/api/v1/projects/shop/schema/drift-heal');
  });
});

describe('runsApi full contract coverage', () => {
  const fetchMock = vi.fn<typeof fetch>();

  beforeEach(() => {
    vi.stubGlobal('fetch', fetchMock);
    fetchMock.mockReset();
  });

  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('covers previews, runs, stats, zero-PII profiling, PII scan/apply, subsetting, and FPE preview', async () => {
    fetchMock.mockImplementation(async (input) => {
      const url = String(input);
      if (url.includes('/runs?limit=200')) {
        return okJson({ data: [{ runId: 'r-1' }] });
      }
      return okJson({ ok: true });
    });

    await api.previewTable('shop', 'ORDERS');
    await api.previewTable('shop', 'ORDERS', 25, SAMPLE_CONFIG);
    await api.previewConnectedGraph('shop');
    await api.previewConnectedGraph('shop', { rowsPerTable: 5, subsetTables: ['ORDERS'] });
    await api.detectPii('shop');
    await api.previewCopyAndMask('shop', {
      sourceJdbcUrl: 'jdbc:postgresql://src/db',
      sourceUsername: 'u',
      sourcePassword: 'p',
    });
    await api.startCopyAndMask('shop', {
      sourceJdbcUrl: 'jdbc:postgresql://src/db',
      sourceUsername: 'u',
      sourcePassword: 'p',
      formats: ['SQL'],
    });
    await api.startGeneration('shop', { formats: ['JSON'] });

    const runsPage = await api.listWorkspaceRuns('shop');
    expect(runsPage).toHaveLength(1);
    fetchMock.mockResolvedValueOnce(okJson([{ runId: 'r-2' }]));
    const runsArr = await api.listWorkspaceRuns('shop');
    expect(runsArr[0].runId).toBe('r-2');

    await api.cancelRun('run/1');
    await api.rollbackRun('run/1', { jdbcUrl: 'jdbc:postgresql://dst/db', chunkSize: 100 });

    await api.previewCurve({ rule: { type: 'RANGE', min: 1, max: 10 } });
    await api.previewScatter({ r: 0.7 });
    await api.fitSamples([1, 2, 3, 4]);
    await api.fitSamples([1, 2, 3, 4], true);
    await api.previewDrift({ start: 100, steps: 10 });
    await api.repairCorrelationMatrix(['a', 'b'], [{ columnA: 'a', columnB: 'b', r: 0.9 }]);

    await api.profileJdbcZeroPii('shop', {
      connection: { jdbcUrl: 'jdbc:postgresql://src/db', username: 'u', password: 'p' },
      privacy: SAMPLE_PRIVACY,
      options: SAMPLE_PROFILE_OPTS,
    });
    const csv = new File(['a,b\n1,2\n'], 'orders.csv', { type: 'text/csv' });
    await api.profileCsvZeroPii('shop', [csv], SAMPLE_PRIVACY, SAMPLE_PROFILE_OPTS);
    await api.profileCsvZeroPii('shop', [csv], SAMPLE_PRIVACY, SAMPLE_PROFILE_OPTS, ' ORDERS ', SAMPLE_CONFIG);

    const profile: StatisticalProfile = {
      schemaVersion: 1,
      generatedAt: '2026-01-01T00:00:00Z',
      sourceKind: 'CSV',
      privacy: SAMPLE_PRIVACY,
      tables: [],
      piiFindings: [],
      notes: [],
    };
    await api.importStatisticalProfile('shop', { profile, options: SAMPLE_PROFILE_OPTS });

    await api.scanPii('shop');
    const finding: PiiFinding = {
      table: 'USERS',
      column: 'EMAIL',
      strategy: 'EMAIL',
      category: 'CONTACT',
      sensitivity: 'HIGH',
      confidence: 0.95,
      source: 'NAME',
      reason: 'Column name matches email',
    };
    await api.applyPii('shop', {
      config: SAMPLE_CONFIG,
      findings: [finding],
      applyGenerationRules: true,
      applyMaskingPolicy: true,
      overwriteExisting: false,
    });
    await api.planSubset('shop', { subset: SAMPLE_SUBSET });
    await api.estimateSubset('shop', {
      sourceJdbcUrl: 'jdbc:postgresql://src/db',
      sourceUsername: 'u',
      sourcePassword: 'p',
      subset: SAMPLE_SUBSET,
    });
    await api.previewFpe('shop', { strategy: 'FPE_SSN', samples: ['123-45-6789'] });

    const urls = fetchMock.mock.calls.map(([u]) => String(u));
    expect(urls).toContain('/api/v1/runs/run%2F1/cancel');
    expect(urls).toContain('/api/v1/runs/run%2F1/rollback');
    expect(urls).toContain('/api/stats/repair-matrix');
    expect(urls).toContain('/api/v1/projects/shop/profile/csv');
    expect(urls).toContain('/api/v1/projects/shop/mask/fpe-preview');
  });
});

describe('securityApi & vendingAndWebhooksApi full contract coverage', () => {
  const fetchMock = vi.fn<typeof fetch>();

  beforeEach(() => {
    vi.stubGlobal('fetch', fetchMock);
    fetchMock.mockReset();
  });

  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('covers auth, memberships, tokens, admin paginated queries, and teams in securityApi', async () => {
    fetchMock.mockImplementation(async () => okJson({ ok: true }));

    await api.getSecretProviders();
    await api.switchDevPersona('admin@sdg.local');
    await api.logout();

    await api.listMemberships('shop');
    await api.grantMembership('shop', { principalType: 'USER', principalId: 'u1', role: 'EDITOR' });
    await api.revokeMembership('shop', 'm/1');

    await api.listApiTokens();
    await api.createApiToken({ tokenName: 'ci', role: 'RUNNER', expiresInDays: 30 });
    await api.revokeApiToken('tok/1');

    await api.getAdminOverview();
    await api.getAdminSummary();
    await api.listAdminProjectsPage({ dialect: 'ALL' });
    await api.listAdminProjectsPage({ q: 'shop', dialect: 'POSTGRESQL', page: 2, size: 25 });
    await api.listAdminTeamsPage({});
    await api.listAdminTeamsPage({ q: 'qa', page: 1, size: 5 });
    await api.getAdminTeamMembersPage('qa team', {});
    await api.getAdminTeamMembersPage('qa team', { q: 'alice', page: 1, size: 20 });
    await api.listAdminUsersPage({ filter: 'ALL' });
    await api.listAdminUsersPage({ q: 'bob', filter: 'ADMINS', page: 1, size: 10 });
    await api.getAdminUserDetail('user/1');
    await api.listAdminAuditPage({ category: 'ALL' });
    await api.listAdminAuditPage({ q: 'delete', category: 'SECURITY', page: 2, size: 50 });
    await api.listAdminTokens();
    expect(api.exportMetaDdlUrl('POSTGRESQL')).toBe('/api/admin/meta-ddl?dialect=POSTGRESQL');
    expect(api.exportMetaDdlUrl('POSTGRESQL', ' sdg_meta ')).toBe(
      '/api/admin/meta-ddl?dialect=POSTGRESQL&schema=sdg_meta'
    );
    await api.setUserAppAdmin('user/1', true);
    await api.listUsers();
    await api.listTeams();
    await api.createTeam({ teamName: 'qa', description: 'QA team' });
    await api.deleteTeam('qa');
    await api.addTeamMember('qa', 'alice@example.com');
    await api.removeTeamMember('qa', 'alice@example.com');

    const urls = fetchMock.mock.calls.map(([u]) => String(u));
    expect(urls).toContain('/api/admin/projects?page=0&size=10');
    expect(urls).toContain('/api/admin/projects?q=shop&dialect=POSTGRESQL&page=2&size=25');
    expect(urls).toContain('/api/admin/teams/qa%20team/members?q=alice&page=1&size=20');
    expect(urls).toContain('/api/admin/users?q=bob&filter=ADMINS&page=1&size=10');
    expect(urls).toContain('/api/admin/audit?q=delete&category=SECURITY&page=2&size=50');
    expect(urls).toContain('/api/teams/qa/members?email=alice%40example.com');
  });

  it('covers scenarios, refill, checkout, leases, renew, release, and webhooks in vendingAndWebhooksApi', async () => {
    fetchMock.mockImplementation(async (input) => {
      const url = String(input);
      if (url.includes('/leases')) {
        return okJson({ data: undefined });
      }
      return okJson({ ok: true });
    });

    const scenarioReq: SaveVendScenarioRequest = {
      slug: 'vip-flow',
      displayName: 'VIP Flow',
      rowsPerTable: 5,
      outputFormat: 'JSON',
    };
    await api.listVendScenarios('shop');
    await api.createVendScenario('shop', scenarioReq);
    await api.updateVendScenario('shop', 'vip-flow', scenarioReq);
    await api.deleteVendScenario('shop', 'vip-flow');
    await api.refillVendPool('shop', 'vip-flow');
    await api.refillVendPool('shop', 'vip-flow', 4);
    await api.checkoutVendScenario('shop', 'vip-flow');
    await api.checkoutVendScenario('shop', 'vip-flow', { holder: 'ci-1', ttlSeconds: 120 }, '  co-key  ');

    const emptyLeases = await api.listVendLeases('shop');
    expect(emptyLeases).toEqual([]);
    await api.listVendLeases('shop', 'vip-flow', 50);

    await api.renewVendLease('shop', 'lease-1');
    await api.renewVendLease('shop', 'lease-1', 600);
    await api.releaseVendLease('shop', 'lease-1');
    await api.releaseVendLease('shop', 'lease-1', { burn: true });

    await api.listWebhooks('shop');
    await api.createWebhook('shop', { targetUrl: 'https://hooks.example.test', events: ['run.completed'] });
    await api.testWebhook('shop', 'wh-1');
    await api.deleteWebhook('shop', 'wh-1');

    const checkoutCall = fetchMock.mock.calls.find(
      ([u, init]) => String(u).endsWith('/checkout') && new Headers(init?.headers).has('Idempotency-Key')
    );
    expect(checkoutCall).toBeDefined();
    expect(new Headers(checkoutCall?.[1]?.headers).get('Idempotency-Key')).toBe('co-key');
  });
});
