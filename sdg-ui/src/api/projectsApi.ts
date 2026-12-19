import type {
  AuditEvent,
  DialectType,
  DriftHealResult,
  DriversResponse,
  ImpactedRule,
  LogicalForeignKeyConfig,
  ProjectConfig,
  ProjectRevision,
  SchemaDiff,
  SchemaResponse,
  SmartRuleSuggestionResult,
  ValidationIssue,
  ValidationQuickFix,
  WorkspaceSummary,
} from '../types';
import { request, requestWithVersion } from './http';

export const projectsApi = {
  getMetadata: () =>
    request<{ allowProjectDelete: boolean; storageMode?: string; storageEngine?: string; authMode?: string }>(
      '/api/metadata'
    ),

  listWorkspaces: () => request<WorkspaceSummary[]>('/api/workspaces'),

  createWorkspace: (payload: { name: string; dialect: DialectType; seed?: number; defaultRows?: number }) =>
    request<WorkspaceSummary>('/api/workspaces', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    }),

  deleteWorkspace: (name: string) =>
    request<void>(`/api/workspaces/${encodeURIComponent(name)}`, { method: 'DELETE' }),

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
    return request<{ seedFile: string; headers?: string[] }>(
      `/api/workspaces/${encodeURIComponent(name)}/seed-files`,
      {
        method: 'POST',
        body: fd,
      }
    );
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

  suggestSmartRules: (name: string, apply = false) =>
    request<SmartRuleSuggestionResult>(
      `/api/workspaces/${encodeURIComponent(name)}/suggest-rules?apply=${apply}`,
      { method: 'POST' }
    ),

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
};
