import type {
  AuditEvent,
  CopyMaskDryRunPreview,
  CopyMaskResponse,
  DetectedPiiColumn,
  DialectType,
  DriversResponse,
  ExportFormat,
  FkHandlingMode,
  GraphPreviewResponse,
  JdbcTargetSpec,
  LogicalForeignKeyConfig,
  MaskStrategy,
  PreviewResponse,
  ProjectConfig,
  ProjectRevision,
  RunStatusResponse,
  SchemaResponse,
  SmartRuleSuggestionResult,
  WorkspaceSummary,
} from './types';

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
    if (body?.message) msg = body.message;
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
  const res = await fetch(url, init);
  if (!res.ok) {
    await parseErrorAndThrow(res);
  }
  const ct = res.headers.get('content-type') ?? '';
  if (ct.includes('application/json')) {
    return (await res.json()) as T;
  }
  return (await res.text()) as unknown as T;
}

async function requestWithVersion<T>(url: string, init?: RequestInit): Promise<{ data: T; version: number | null }> {
  const res = await fetch(url, init);
  if (!res.ok) {
    await parseErrorAndThrow(res);
  }
  const verHdr = res.headers.get('X-SDG-Version');
  const parsed = verHdr ? Number(verHdr) : NaN;
  const version = Number.isFinite(parsed) && parsed > 0 ? parsed : null;
  const ct = res.headers.get('content-type') ?? '';
  const data = ct.includes('application/json')
    ? ((await res.json()) as T)
    : ((await res.text()) as unknown as T);
  return { data, version };
}

export const api = {
  getMetadata: () =>
    request<{ allowProjectDelete: boolean; storageMode?: string; storageEngine?: string }>('/api/metadata'),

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
};
