import type {
  AdminOverviewResponse,
  AdminProjectSummaryRow,
  AdminSummaryResponse,
  AdminUserRecord,
  AdminUserSummaryRow,
  ApiTokenRecord,
  AuditEvent,
  AuthMeResponse,
  AutoPiiResponse,
  BulkLoadMode,
  ColumnRuleConfig,
  CopyMaskDryRunPreview,
  CopyMaskResponse,
  CorrelationPairConfig,
  CreatedApiToken,
  DetectedPiiColumn,
  DialectType,
  DriftHealResult,
  DriversResponse,
  EphemeralJdbcTarget,
  ExportFormat,
  FkHandlingMode,
  FpeColumnConfig,
  FpePreviewResponse,
  GraphPreviewResponse,
  ImpactedRule,
  JdbcTargetSpec,
  LogicalForeignKeyConfig,
  MaskStrategy,
  MembershipRecord,
  PageResponse,
  PiiFinding,
  PreviewResponse,
  PrivacySettings,
  ProfileApplyOptions,
  ProfileResponse,
  ProjectConfig,
  ProjectMembershipsResponse,
  ProjectRevision,
  ProjectRole,
  RunStatusResponse,
  SaveVendScenarioRequest,
  SchemaDiff,
  SchemaResponse,
  SmartRuleSuggestionResult,
  StaticSubsetPlan,
  StatisticalProfile,
  SubsetConfig,
  SubsetEstimate,
  TeamDetailPageResponse,
  TeamRecord,
  TeamSummaryRecord,
  ValidationIssue,
  ValidationQuickFix,
  VendCheckoutResponse,
  VendLeaseView,
  VendOutputFormat,
  VendRefillResponse,
  VendReleaseResponse,
  VendResponse,
  VendScenarioSummary,
  WorkspaceSummary,
} from './types';

function readCsrfTokenCookie(): string | null {
  try {
    const match = document.cookie.match(/(?:^|;\s*)XSRF-TOKEN=([^;]+)/);
    return match ? decodeURIComponent(match[1]) : null;
  } catch {
    return null;
  }
}

function withCsrfHeader(init?: RequestInit): RequestInit | undefined {
  const method = (init?.method ?? 'GET').toUpperCase();
  if (method === 'GET' || method === 'HEAD' || method === 'OPTIONS') return init;
  const token = readCsrfTokenCookie();
  if (!token) return init;
  const headers = new Headers(init?.headers ?? {});
  if (!headers.has('X-XSRF-TOKEN')) {
    headers.set('X-XSRF-TOKEN', token);
  }
  return { ...init, headers };
}

export class ApiConflictError extends Error {
  readonly currentVersion: number | null;
  readonly expectedVersion: number | null;

  constructor(message: string, currentVersion: number | null, expectedVersion: number | null) {
    super(message);
    this.name = 'ApiConflictError';
    this.currentVersion = currentVersion;
    this.expectedVersion = expectedVersion;
  }
}

async function parseErrorAndThrow(res: Response): Promise<never> {
  let msg = `${res.status} ${res.statusText}`;
  let currentVersion: number | null = null;
  let expectedVersion: number | null = null;
  try {
    const body = await res.json();
    if (body?.detail) msg = body.detail;
    else if (body?.message) msg = body.message;
    else if (body?.error) msg = body.error;
    if (typeof body?.currentVersion === 'number') currentVersion = body.currentVersion;
    if (typeof body?.expectedVersion === 'number') expectedVersion = body.expectedVersion;
  } catch {
    // keep HTTP text
  }
  if (res.status === 409) {
    throw new ApiConflictError(msg, currentVersion, expectedVersion);
  }
  throw new Error(msg);
}

async function request<T>(url: string, init?: RequestInit): Promise<T> {
  const res = await fetch(url, withCsrfHeader(init));
  if (!res.ok) {
    if (res.status === 401 && !url.startsWith('/api/auth/me') && typeof window !== 'undefined') {
      window.dispatchEvent(new CustomEvent('sdg:unauthorized'));
    }
    await parseErrorAndThrow(res);
  }
  if (res.status === 204) {
    return undefined as T;
  }
  const ct = res.headers.get('content-type') ?? '';
  if (ct.includes('application/json') || ct.includes('+json')) {
    return (await res.json()) as T;
  }
  return (await res.text()) as unknown as T;
}

async function requestWithVersion<T>(url: string, init?: RequestInit): Promise<{ data: T; version: number | null }> {
  const res = await fetch(url, withCsrfHeader(init));
  if (!res.ok) {
    if (res.status === 401 && !url.startsWith('/api/auth/me') && typeof window !== 'undefined') {
      window.dispatchEvent(new CustomEvent('sdg:unauthorized'));
    }
    await parseErrorAndThrow(res);
  }
  const verHdr = res.headers.get('X-SDG-Version');
  const parsed = verHdr ? Number(verHdr) : NaN;
  const version = Number.isFinite(parsed) && parsed > 0 ? parsed : null;
  const ct = res.headers.get('content-type') ?? '';
  const data = ct.includes('application/json') || ct.includes('+json')
    ? ((await res.json()) as T)
    : ((await res.text()) as unknown as T);
  return { data, version };
}

export const api = {
  getAuthMe: () => request<AuthMeResponse>('/api/auth/me'),

  switchDevPersona: (persona: string) =>
    request<AuthMeResponse>('/api/auth/dev-switch', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ persona }),
    }),

  logout: () => request<{ loggedOut: boolean; endSessionUrl?: string }>('/api/auth/logout', { method: 'POST' }),

  listMemberships: (name: string) =>
    request<ProjectMembershipsResponse>(`/api/workspaces/${encodeURIComponent(name)}/memberships`),

  grantMembership: (
    name: string,
    payload: { principalType: 'USER' | 'GROUP'; principalId: string; role: ProjectRole }
  ) =>
    request<MembershipRecord>(`/api/workspaces/${encodeURIComponent(name)}/memberships`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    }),

  revokeMembership: (name: string, membershipId: string) =>
    request<void>(
      `/api/workspaces/${encodeURIComponent(name)}/memberships/${encodeURIComponent(membershipId)}`,
      { method: 'DELETE' }
    ),

  listApiTokens: () => request<ApiTokenRecord[]>('/api/tokens'),

  getAdminOverview: () => request<AdminOverviewResponse>('/api/admin/overview'),

  getAdminSummary: () => request<AdminSummaryResponse>('/api/admin/summary'),

  listAdminProjectsPage: (params: { q?: string; dialect?: string; page?: number; size?: number }) => {
    const qs = new URLSearchParams();
    if (params.q) qs.set('q', params.q);
    if (params.dialect && params.dialect !== 'ALL') qs.set('dialect', params.dialect);
    qs.set('page', String(params.page ?? 0));
    qs.set('size', String(params.size ?? 10));
    return request<PageResponse<AdminProjectSummaryRow>>(`/api/admin/projects?${qs.toString()}`);
  },

  listAdminTeamsPage: (params: { q?: string; page?: number; size?: number }) => {
    const qs = new URLSearchParams();
    if (params.q) qs.set('q', params.q);
    qs.set('page', String(params.page ?? 0));
    qs.set('size', String(params.size ?? 10));
    return request<PageResponse<TeamSummaryRecord>>(`/api/admin/teams?${qs.toString()}`);
  },

  getAdminTeamMembersPage: (teamName: string, params: { q?: string; page?: number; size?: number }) => {
    const qs = new URLSearchParams();
    if (params.q) qs.set('q', params.q);
    qs.set('page', String(params.page ?? 0));
    qs.set('size', String(params.size ?? 15));
    return request<TeamDetailPageResponse>(
      `/api/admin/teams/${encodeURIComponent(teamName)}/members?${qs.toString()}`
    );
  },

  listAdminUsersPage: (params: { q?: string; filter?: string; page?: number; size?: number }) => {
    const qs = new URLSearchParams();
    if (params.q) qs.set('q', params.q);
    if (params.filter && params.filter !== 'ALL') qs.set('filter', params.filter);
    qs.set('page', String(params.page ?? 0));
    qs.set('size', String(params.size ?? 15));
    return request<PageResponse<AdminUserSummaryRow>>(`/api/admin/users?${qs.toString()}`);
  },

  getAdminUserDetail: (userId: string) =>
    request<AdminUserRecord>(`/api/admin/users/${encodeURIComponent(userId)}`),

  listAdminAuditPage: (params: { q?: string; category?: string; page?: number; size?: number }) => {
    const qs = new URLSearchParams();
    if (params.q) qs.set('q', params.q);
    if (params.category && params.category !== 'ALL') qs.set('category', params.category);
    qs.set('page', String(params.page ?? 0));
    qs.set('size', String(params.size ?? 15));
    return request<PageResponse<AuditEvent>>(`/api/admin/audit?${qs.toString()}`);
  },

  listAdminTokens: () => request<ApiTokenRecord[]>('/api/admin/tokens'),

  exportMetaDdlUrl: (dialect: string, schema?: string) => {
    const qs = new URLSearchParams({ dialect });
    if (schema?.trim()) qs.set('schema', schema.trim());
    return `/api/admin/meta-ddl?${qs.toString()}`;
  },

  setUserAppAdmin: (userId: string, appAdmin: boolean) =>
    request<AdminUserRecord>(`/api/admin/users/${encodeURIComponent(userId)}/app-admin`, {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ appAdmin }),
    }),

  listUsers: () => request<AdminUserRecord[]>('/api/users'),

  listTeams: () => request<TeamRecord[]>('/api/teams'),

  createTeam: (payload: { teamName: string; description: string }) =>
    request<TeamRecord>('/api/teams', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    }),

  deleteTeam: (teamName: string) =>
    request<{ deleted: string }>(`/api/teams/${encodeURIComponent(teamName)}`, {
      method: 'DELETE',
    }),

  addTeamMember: (teamName: string, email: string) =>
    request<TeamRecord>(`/api/teams/${encodeURIComponent(teamName)}/members`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ email }),
    }),

  removeTeamMember: (teamName: string, email: string) =>
    request<TeamRecord>(
      `/api/teams/${encodeURIComponent(teamName)}/members?email=${encodeURIComponent(email)}`,
      { method: 'DELETE' }
    ),

  renameWorkspace: (name: string, newName: string) =>
    request<WorkspaceSummary>(`/api/workspaces/${encodeURIComponent(name)}/rename`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ newName }),
    }),

  cloneWorkspace: (name: string, targetName: string) =>
    request<WorkspaceSummary>(`/api/workspaces/${encodeURIComponent(name)}/clone`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ targetName }),
    }),

  createApiToken: (payload: {
    tokenName: string;
    projectScope?: string | null;
    role: ProjectRole;
    expiresInDays?: number;
  }) =>
    request<CreatedApiToken>('/api/tokens', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    }),

  revokeApiToken: (tokenId: string) =>
    request<void>(`/api/tokens/${encodeURIComponent(tokenId)}`, { method: 'DELETE' }),

  getMetadata: () =>
    request<{ allowProjectDelete: boolean; storageMode?: string; storageEngine?: string; authMode?: string }>('/api/metadata'),

  listWorkspaces: () => request<WorkspaceSummary[]>('/api/workspaces'),

  createWorkspace: (payload: { name: string; dialect: DialectType; seed?: number; defaultRows?: number }) =>
    request<WorkspaceSummary>('/api/workspaces', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    }),

  deleteWorkspace: (name: string) =>
    request<void>(`/api/workspaces/${encodeURIComponent(name)}`, { method: 'DELETE' }),

  importWorkspaceZip: (file: File, name?: string) => {
    const fd = new FormData();
    fd.append('file', file);
    const qs = name ? `?name=${encodeURIComponent(name)}` : '';
    return request<WorkspaceSummary>(`/api/workspaces/import-zip${qs}`, {
      method: 'POST',
      body: fd,
    });
  },

  listDrivers: () => request<DriversResponse>('/api/drivers'),

  uploadDriverJar: (file: File) => {
    const fd = new FormData();
    fd.append('file', file);
    return request<DriversResponse>('/api/drivers/upload', {
      method: 'POST',
      body: fd,
    });
  },

  addDataSource: (name: string, payload: { id: string; name: string; dialect: DialectType }) =>
    request<SchemaResponse>(`/api/workspaces/${encodeURIComponent(name)}/datasources`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    }),

  removeDataSource: (name: string, dsId: string) =>
    request<SchemaResponse>(
      `/api/workspaces/${encodeURIComponent(name)}/datasources/${encodeURIComponent(dsId)}`,
      { method: 'DELETE' }
    ),

  addMapping: (name: string, mapping: LogicalForeignKeyConfig) =>
    request<SchemaResponse>(`/api/workspaces/${encodeURIComponent(name)}/mappings`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(mapping),
    }),

  removeMapping: (name: string, mappingName: string) =>
    request<SchemaResponse>(
      `/api/workspaces/${encodeURIComponent(name)}/mappings/${encodeURIComponent(mappingName)}`,
      { method: 'DELETE' }
    ),

  getSchema: (name: string) =>
    request<SchemaResponse>(`/api/workspaces/${encodeURIComponent(name)}/schema`),

  reloadFromDdls: (name: string) =>
    request<SchemaResponse>(`/api/workspaces/${encodeURIComponent(name)}/schema/reload-ddls`, {
      method: 'POST',
    }),

  getConfig: (name: string) =>
    request<ProjectConfig>(`/api/workspaces/${encodeURIComponent(name)}/config`),

  getConfigWithVersion: (name: string) =>
    requestWithVersion<ProjectConfig>(`/api/workspaces/${encodeURIComponent(name)}/config`),

  saveConfig: (name: string, config: ProjectConfig, expectedVersion?: number | null, summary?: string) => {
    const qs = summary ? `?summary=${encodeURIComponent(summary)}` : '';
    const headers: Record<string, string> = { 'Content-Type': 'application/json' };
    if (expectedVersion != null && expectedVersion > 0) {
      headers['If-Match'] = `"v${expectedVersion}"`;
    }
    return requestWithVersion<ProjectConfig>(`/api/workspaces/${encodeURIComponent(name)}/config${qs}`, {
      method: 'PUT',
      headers,
      body: JSON.stringify(config),
    });
  },

  getConfigYaml: (name: string) =>
    request<string>(`/api/workspaces/${encodeURIComponent(name)}/config/yaml`),

  saveConfigYaml: (name: string, yaml: string, expectedVersion?: number | null, summary?: string) => {
    const qs = summary ? `?summary=${encodeURIComponent(summary)}` : '';
    const headers: Record<string, string> = { 'Content-Type': 'text/plain' };
    if (expectedVersion != null && expectedVersion > 0) {
      headers['If-Match'] = `"v${expectedVersion}"`;
    }
    return requestWithVersion<ProjectConfig>(`/api/workspaces/${encodeURIComponent(name)}/config/yaml${qs}`, {
      method: 'PUT',
      headers,
      body: yaml,
    });
  },

  listRevisions: (name: string) =>
    request<ProjectRevision[]>(`/api/workspaces/${encodeURIComponent(name)}/revisions`),

  getRevision: (name: string, revNo: number) =>
    request<ProjectRevision>(`/api/workspaces/${encodeURIComponent(name)}/revisions/${revNo}`),

  restoreRevision: (name: string, revNo: number) =>
    requestWithVersion<ProjectConfig>(`/api/workspaces/${encodeURIComponent(name)}/revisions/${revNo}/restore`, {
      method: 'POST',
    }),

  listWorkspaceAudit: (name: string, limit = 50) =>
    request<AuditEvent[]>(`/api/workspaces/${encodeURIComponent(name)}/audit?limit=${limit}`),

  uploadDdlFile: (name: string, file: File, dataSourceId?: string) => {
    const fd = new FormData();
    fd.append('file', file);
    const qs = dataSourceId ? `?dataSourceId=${encodeURIComponent(dataSourceId)}` : '';
    return request<SchemaResponse>(`/api/workspaces/${encodeURIComponent(name)}/ddls${qs}`, {
      method: 'POST',
      body: fd,
    });
  },

  uploadDdlText: (name: string, filename: string, sql: string, dataSourceId?: string) => {
    const qs = new URLSearchParams({ filename });
    if (dataSourceId) qs.set('dataSourceId', dataSourceId);
    return request<SchemaResponse>(
      `/api/workspaces/${encodeURIComponent(name)}/ddls/text?${qs.toString()}`,
      {
        method: 'POST',
        headers: { 'Content-Type': 'text/plain' },
        body: sql,
      }
    );
  },

  uploadSeedFile: (name: string, file: File) => {
    const fd = new FormData();
    fd.append('file', file);
    return request<{ seedFile: string; headers?: string[] }>(`/api/workspaces/${encodeURIComponent(name)}/seed-files`, {
      method: 'POST',
      body: fd,
    });
  },

  testDb: (payload: { jdbcUrl: string; username: string; password: string; dialect?: DialectType }) =>
    request<{ connected: boolean; productName?: string; productVersion?: string; error?: string }>(
      '/api/db/test',
      {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      }
    ),

  discoverSchemas: (payload: { jdbcUrl: string; username: string; password: string; dialect?: DialectType }) =>
    request<{ items: string[]; error?: string }>('/api/db/schemas', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    }),

  discoverTables: (payload: {
    jdbcUrl: string;
    username: string;
    password: string;
    dialect?: DialectType;
    schemas?: string[];
  }) =>
    request<{ items: string[]; error?: string }>('/api/db/tables', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    }),

  resolveTableDependencies: (payload: {
    jdbcUrl: string;
    username: string;
    password: string;
    dialect?: DialectType;
    schemas?: string[];
    selectedTables: string[];
    includeParents?: boolean;
    includeChildren?: boolean;
    childDepth?: number;
  }) =>
    request<{
      selectedTables: string[];
      addedParents: string[];
      addedChildren: string[];
      reasons: Record<string, string>;
      allTables: string[];
      error?: string;
    }>('/api/db/resolve-dependencies', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    }),

  introspectLiveDb: (
    name: string,
    payload: {
      jdbcUrl: string;
      username: string;
      password: string;
      dialect?: DialectType;
      schemas?: string[];
      dataSourceId?: string;
      includeTables?: string[];
    }
  ) =>
    request<SchemaResponse>(`/api/workspaces/${encodeURIComponent(name)}/introspect`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    }),

  profileLiveDb: (
    name: string,
    payload: {
      jdbcUrl: string;
      username: string;
      password: string;
      dialect?: DialectType;
      schemas?: string[];
      dataSourceId?: string;
      includeTables?: string[];
    }
  ) =>
    request<ProjectConfig>(`/api/workspaces/${encodeURIComponent(name)}/profile`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    }),

  previewTable: (name: string, table: string, sampleSize = 10, configOverride?: ProjectConfig) =>
    request<PreviewResponse>(`/api/workspaces/${encodeURIComponent(name)}/preview`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ table, sampleSize, configOverride }),
    }),

  previewConnectedGraph: (
    name: string,
    payload: { rowsPerTable?: number; subsetTables?: string[]; includeChildTables?: boolean } = {}
  ) =>
    request<GraphPreviewResponse>(`/api/workspaces/${encodeURIComponent(name)}/preview-graph`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    }),

  detectPii: (name: string) =>
    request<DetectedPiiColumn[]>(`/api/workspaces/${encodeURIComponent(name)}/detect-pii`),

  previewCopyAndMask: (
    name: string,
    payload: {
      sourceDataSourceId?: string;
      sourceJdbcUrl: string;
      sourceUsername: string;
      sourcePassword: string;
      sourceDialect?: DialectType;
      targetJdbcUrl?: string;
      targetUsername?: string;
      targetPassword?: string;
      fkMode?: FkHandlingMode;
      seed?: number;
      maskSecret?: string;
      sampleRows?: number;
      includedTables?: string[];
      tableWhereClauses?: Record<string, string>;
      masksByTable?: Record<string, Record<string, MaskStrategy>>;
      subset?: SubsetConfig | null;
      fpeOptions?: Record<string, Record<string, FpeColumnConfig>>;
    }
  ) =>
    request<CopyMaskDryRunPreview>(`/api/workspaces/${encodeURIComponent(name)}/copy-mask/preview`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    }),

  startCopyAndMask: (
    name: string,
    payload: {
      sourceDataSourceId?: string;
      sourceJdbcUrl: string;
      sourceUsername: string;
      sourcePassword: string;
      sourceDialect?: DialectType;
      targetJdbcUrl?: string;
      targetUsername?: string;
      targetPassword?: string;
      targetLoadMode?: 'APPEND' | 'CLEAN_AND_LOAD';
      allowProdOverride?: boolean;
      allowSameDatabase?: boolean;
      fkMode?: FkHandlingMode;
      revalidateConstraints?: boolean;
      preserveSourceIds?: boolean;
      formats: ExportFormat[];
      seed?: number;
      maskSecret?: string;
      maxRowsPerTable?: number;
      batchCommitSize?: number;
      parallelism?: number;
      includedTables?: string[];
      tableWhereClauses?: Record<string, string>;
      tableRowLimits?: Record<string, number>;
      masksByTable?: Record<string, Record<string, MaskStrategy>>;
      subset?: SubsetConfig | null;
      fpeOptions?: Record<string, Record<string, FpeColumnConfig>>;
      bulkLoadMode?: BulkLoadMode;
      allowLocalInfile?: boolean;
      generateBulkScripts?: boolean;
    }
  ) =>
    request<RunStatusResponse>(`/api/workspaces/${encodeURIComponent(name)}/copy-mask/start`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    }),

  runCopyAndMask: (
    name: string,
    payload: {
      sourceDataSourceId?: string;
      sourceJdbcUrl: string;
      sourceUsername: string;
      sourcePassword: string;
      sourceDialect?: DialectType;
      targetJdbcUrl?: string;
      targetUsername?: string;
      targetPassword?: string;
      targetLoadMode?: 'APPEND' | 'CLEAN_AND_LOAD';
      allowProdOverride?: boolean;
      allowSameDatabase?: boolean;
      fkMode?: FkHandlingMode;
      revalidateConstraints?: boolean;
      preserveSourceIds?: boolean;
      formats: ExportFormat[];
      seed?: number;
      maskSecret?: string;
      maxRowsPerTable?: number;
      batchCommitSize?: number;
      parallelism?: number;
      includedTables?: string[];
      tableWhereClauses?: Record<string, string>;
      tableRowLimits?: Record<string, number>;
      masksByTable?: Record<string, Record<string, MaskStrategy>>;
    }
  ) =>
    request<CopyMaskResponse>(`/api/workspaces/${encodeURIComponent(name)}/copy-mask`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    }),

  suggestSmartRules: (name: string, apply = false) =>
    request<SmartRuleSuggestionResult>(
      `/api/workspaces/${encodeURIComponent(name)}/suggest-rules?apply=${apply}`,
      { method: 'POST' }
    ),

  startGeneration: (
    name: string,
    payload: {
      formats: ExportFormat[];
      seedOverride?: number;
      jdbcUrl?: string;
      username?: string;
      password?: string;
      loadMode?: 'APPEND' | 'CLEAN_AND_LOAD';
      allowProdOverride?: boolean;
      jdbcTargets?: Record<string, JdbcTargetSpec>;
      subsetTables?: string[];
      includeChildTables?: boolean;
      bulkLoadMode?: BulkLoadMode;
      allowLocalInfile?: boolean;
      generateBulkScripts?: boolean;
    }
  ) =>
    request<RunStatusResponse>(`/api/workspaces/${encodeURIComponent(name)}/generate`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    }),

  /** Strictly fetches runs belonging ONLY to the specified project. */
  listWorkspaceRuns: (name: string) =>
    request<RunStatusResponse[]>(`/api/workspaces/${encodeURIComponent(name)}/runs`),

  cancelRun: (runId: string) =>
    request<RunStatusResponse>(`/api/runs/${encodeURIComponent(runId)}/cancel`, {
      method: 'POST',
    }),

  rollbackRun: (
    runId: string,
    payload: {
      jdbcUrl?: string;
      username?: string;
      password?: string;
      chunkSize?: number;
      jdbcTargets?: Record<string, JdbcTargetSpec>;
    }
  ) =>
    request<{ runId: string; totalDeleted: number; deletedByTable: Record<string, number> }>(
      `/api/runs/${encodeURIComponent(runId)}/rollback`,
      {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      }
    ),

  previewCurve: (
    payload: {
      rule: ColumnRuleConfig;
      min?: number;
      max?: number;
      logicalType?: string;
      buckets?: number;
      sampleCount?: number;
      seed?: number;
    },
    signal?: AbortSignal
  ) =>
    request<{
      distribution: string;
      temporal: boolean;
      points: { x: number; label: string; density: number }[];
      samples: string[];
      summary: {
        min: number;
        p10: number;
        median: number;
        p90: number;
        max: number;
        mean: number;
        stdDev: number;
        zeroRate: number;
      } | null;
    }>('/api/stats/preview-curve', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
      signal,
    }),

  previewScatter: (
    payload: {
      ruleX?: ColumnRuleConfig;
      minX?: number;
      maxX?: number;
      ruleY?: ColumnRuleConfig;
      minY?: number;
      maxY?: number;
      r: number;
      tailDegreesOfFreedom?: number;
      count?: number;
      seed?: number;
    },
    signal?: AbortSignal
  ) =>
    request<{
      points: { x: number; y: number }[];
      targetR: number;
      observedR: number;
    }>('/api/stats/preview-scatter', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
      signal,
    }),

  fitSamples: (samples: number[], discrete = false) =>
    request<{
      recommendedDistribution: string;
      explanation: string;
      fitScorePct: number;
      ksDistance: number;
      suggestedRule: ColumnRuleConfig;
    }>('/api/stats/fit-samples', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ samples, discrete }),
    }),

  previewDrift: (
    payload: {
      min?: number;
      max?: number;
      start?: number;
      anchor?: number;
      autocorrelation?: number;
      driftPerStep?: number;
      driftPctPerStep?: number;
      shockStdDev?: number;
      steps?: number;
      paths?: number;
      seed?: number;
    },
    signal?: AbortSignal
  ) =>
    request<{
      min: number;
      max: number;
      start: number;
      paths: number[][];
    }>('/api/stats/preview-drift', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
      signal,
    }),

  repairCorrelationMatrix: (variables: string[], correlations: CorrelationPairConfig[]) =>
    request<{
      wasModified: boolean;
      maxDelta: number;
      correlations: CorrelationPairConfig[];
    }>('/api/stats/repair-matrix', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ variables, correlations }),
    }),

  validateDraft: (name: string, config?: ProjectConfig, signal?: AbortSignal) =>
    request<ValidationIssue[]>(`/api/workspaces/${encodeURIComponent(name)}/validate`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(config ?? null),
      signal,
    }),

  applyValidationFix: (name: string, config: ProjectConfig, quickFix: ValidationQuickFix) =>
    request<{ config: ProjectConfig; issues: ValidationIssue[] }>(
      `/api/workspaces/${encodeURIComponent(name)}/validate/apply-fix`,
      {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ config, quickFix }),
      }
    ),

  profileJdbcZeroPii: (
    name: string,
    payload: {
      connection: {
        jdbcUrl: string;
        username: string;
        password: string;
        dialect?: DialectType;
        schemas?: string[];
        dataSourceId?: string;
        includeTables?: string[];
      };
      privacy: PrivacySettings;
      options: ProfileApplyOptions;
      configOverride?: ProjectConfig | null;
      save?: boolean;
    },
    signal?: AbortSignal
  ) =>
    request<ProfileResponse>(`/api/workspaces/${encodeURIComponent(name)}/profile/jdbc`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
      signal,
    }),

  profileCsvZeroPii: (
    name: string,
    files: File[],
    privacy: PrivacySettings,
    options: ProfileApplyOptions,
    table?: string | null,
    configOverride?: ProjectConfig | null,
    signal?: AbortSignal
  ) => {
    const fd = new FormData();
    for (const f of files) fd.append('files', f);
    if (table && table.trim()) fd.append('table', table.trim());
    fd.append('privacy', JSON.stringify(privacy));
    fd.append('options', JSON.stringify(options));
    if (configOverride) fd.append('config', JSON.stringify(configOverride));
    return request<ProfileResponse>(`/api/workspaces/${encodeURIComponent(name)}/profile/csv`, {
      method: 'POST',
      body: fd,
      signal,
    });
  },

  importStatisticalProfile: (
    name: string,
    payload: {
      profile: StatisticalProfile;
      options: ProfileApplyOptions;
      configOverride?: ProjectConfig | null;
    },
    signal?: AbortSignal
  ) =>
    request<ProfileResponse>(`/api/workspaces/${encodeURIComponent(name)}/profile/import`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
      signal,
    }),

  scanPii: (name: string, signal?: AbortSignal) =>
    request<{ findings: PiiFinding[] }>(`/api/workspaces/${encodeURIComponent(name)}/pii/scan`, {
      method: 'POST',
      signal,
    }),

  applyPii: (
    name: string,
    payload: {
      config?: ProjectConfig | null;
      findings: PiiFinding[];
      applyGenerationRules: boolean;
      applyMaskingPolicy: boolean;
      overwriteExisting: boolean;
    }
  ) =>
    request<AutoPiiResponse>(`/api/workspaces/${encodeURIComponent(name)}/pii/apply`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    }),

  analyzeDriftImpact: (
    name: string,
    diff: SchemaDiff,
    config?: ProjectConfig | null,
    signal?: AbortSignal
  ) =>
    request<ImpactedRule[]>(`/api/workspaces/${encodeURIComponent(name)}/schema/drift-impact`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ diff, config: config ?? null }),
      signal,
    }),

  autoHealDrift: (name: string, config?: ProjectConfig | null) =>
    request<DriftHealResult>(`/api/workspaces/${encodeURIComponent(name)}/schema/drift-heal`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ config: config ?? null }),
    }),

  planSubset: (
    name: string,
    payload: { subset: SubsetConfig; dataSourceId?: string; configOverride?: ProjectConfig | null },
    signal?: AbortSignal
  ) =>
    request<StaticSubsetPlan>(`/api/workspaces/${encodeURIComponent(name)}/subset/plan`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
      signal,
    }),

  estimateSubset: (
    name: string,
    payload: {
      sourceJdbcUrl: string;
      sourceUsername: string;
      sourcePassword: string;
      sourceDialect?: DialectType;
      sourceDataSourceId?: string;
      seed?: number;
      subset: SubsetConfig;
      configOverride?: ProjectConfig | null;
    },
    signal?: AbortSignal
  ) =>
    request<SubsetEstimate>(`/api/workspaces/${encodeURIComponent(name)}/subset/estimate`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
      signal,
    }),

  previewFpe: (
    name: string,
    payload: {
      strategy: MaskStrategy;
      fpeConfig?: FpeColumnConfig | null;
      samples: string[];
      seed?: number;
      maskSecret?: string;
    },
    signal?: AbortSignal
  ) =>
    request<FpePreviewResponse>(`/api/workspaces/${encodeURIComponent(name)}/mask/fpe-preview`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
      signal,
    }),

  vendStateless: (
    workspace: string,
    payload: {
      rowsPerTable?: number;
      seed?: number;
      subsetTables?: string[];
      includeChildTables?: boolean;
      format?: VendOutputFormat;
    },
    idempotencyKey?: string
  ) => {
    const headers: Record<string, string> = { 'Content-Type': 'application/json' };
    if (idempotencyKey && idempotencyKey.trim()) headers['Idempotency-Key'] = idempotencyKey.trim();
    return request<VendResponse>(`/api/v1/vend/${encodeURIComponent(workspace)}`, {
      method: 'POST',
      headers,
      body: JSON.stringify(payload),
    });
  },

  listVendScenarios: (workspace: string) =>
    request<VendScenarioSummary[]>(`/api/v1/vend/${encodeURIComponent(workspace)}/scenarios`),

  createVendScenario: (workspace: string, payload: SaveVendScenarioRequest) =>
    request<VendScenarioSummary>(`/api/v1/vend/${encodeURIComponent(workspace)}/scenarios`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    }),

  updateVendScenario: (workspace: string, slug: string, payload: SaveVendScenarioRequest) =>
    request<VendScenarioSummary>(
      `/api/v1/vend/${encodeURIComponent(workspace)}/scenarios/${encodeURIComponent(slug)}`,
      {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      }
    ),

  deleteVendScenario: (workspace: string, slug: string) =>
    request<void>(`/api/v1/vend/${encodeURIComponent(workspace)}/scenarios/${encodeURIComponent(slug)}`, {
      method: 'DELETE',
    }),

  refillVendPool: (workspace: string, slug: string, count?: number) =>
    request<VendRefillResponse>(
      `/api/v1/vend/${encodeURIComponent(workspace)}/scenarios/${encodeURIComponent(slug)}/refill`,
      {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(count != null ? { count } : {}),
      }
    ),

  checkoutVendScenario: (
    workspace: string,
    slug: string,
    payload?: {
      holder?: string;
      ttlSeconds?: number;
      format?: VendOutputFormat;
      targetJdbc?: EphemeralJdbcTarget;
    },
    idempotencyKey?: string
  ) => {
    const headers: Record<string, string> = { 'Content-Type': 'application/json' };
    if (idempotencyKey && idempotencyKey.trim()) headers['Idempotency-Key'] = idempotencyKey.trim();
    return request<VendCheckoutResponse>(
      `/api/v1/vend/${encodeURIComponent(workspace)}/scenarios/${encodeURIComponent(slug)}/checkout`,
      {
        method: 'POST',
        headers,
        body: JSON.stringify(payload ?? {}),
      }
    );
  },

  listVendLeases: (workspace: string, scenarioSlug?: string, limit = 100) => {
    const qs = new URLSearchParams({ limit: String(limit) });
    if (scenarioSlug) qs.set('scenario', scenarioSlug);
    return request<VendLeaseView[]>(`/api/v1/vend/${encodeURIComponent(workspace)}/leases?${qs.toString()}`);
  },

  renewVendLease: (workspace: string, leaseId: string, ttlSeconds?: number) =>
    request<VendLeaseView>(
      `/api/v1/vend/${encodeURIComponent(workspace)}/leases/${encodeURIComponent(leaseId)}/renew`,
      {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(ttlSeconds != null ? { ttlSeconds } : {}),
      }
    ),

  releaseVendLease: (
    workspace: string,
    leaseId: string,
    payload?: { burn?: boolean; skipRollback?: boolean; targetJdbc?: EphemeralJdbcTarget }
  ) =>
    request<VendReleaseResponse>(
      `/api/v1/vend/${encodeURIComponent(workspace)}/leases/${encodeURIComponent(leaseId)}/release`,
      {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload ?? {}),
      }
    ),

  listWebhooks: (project: string) =>
    request<WebhookRecord[]>(`/api/v1/projects/${encodeURIComponent(project)}/webhooks`),

  createWebhook: (
    project: string,
    payload: { targetUrl: string; events: string[]; signingSecret?: string; enabled?: boolean }
  ) =>
    request<WebhookRecord>(`/api/v1/projects/${encodeURIComponent(project)}/webhooks`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    }),

  deleteWebhook: (project: string, webhookId: string) =>
    request<void>(`/api/v1/projects/${encodeURIComponent(project)}/webhooks/${encodeURIComponent(webhookId)}`, {
      method: 'DELETE',
    }),

  testWebhook: (project: string, webhookId: string) =>
    request<WebhookTestResult>(
      `/api/v1/projects/${encodeURIComponent(project)}/webhooks/${encodeURIComponent(webhookId)}/test`,
      { method: 'POST' }
    ),
};

export interface WebhookRecord {
  webhookId: string;
  projectName: string;
  targetUrl: string;
  signingSecret: string;
  events: string[];
  enabled: boolean;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

export interface WebhookTestResult {
  webhookId: string;
  deliveryId: string;
  delivered: boolean;
  statusCode: number;
  durationMs: number;
  error: string | null;
}
