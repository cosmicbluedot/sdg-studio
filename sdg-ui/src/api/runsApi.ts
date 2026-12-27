import type { ApiSchemas } from '../generated/openapi-types';
import type {
  AutoPiiResponse,
  BulkLoadMode,
  ChaosConfig,
  ColumnRuleConfig,
  CopyMaskDryRunPreview,
  CopyMaskResumeFields,
  CorrelationPairConfig,
  CursorPage,
  DetectedPiiColumn,
  DialectType,
  ExportFormat,
  FkHandlingMode,
  FpeColumnConfig,
  FpePreviewResponse,
  GraphPreviewResponse,
  JdbcTargetSpec,
  MaskStrategy,
  ParquetColumnSchema,
  ParquetPreviewResponse,
  PiiFinding,
  PreviewResponse,
  PrivacySettings,
  ProfileApplyOptions,
  ProfileResponse,
  ProjectConfig,
  RunStatusResponse,
  StaticSubsetPlan,
  StatisticalProfile,
  SubsetConfig,
  SubsetEstimate,
} from '../types';
import { buildApiPath, request } from './http';

export type ParquetCompressionCodec = NonNullable<ApiSchemas['StartRunRequest']['parquetCompression']>;
export type ColumnPolicyStatus = ApiSchemas['PiiColumnFinding']['status'];
export type PiiColumnFinding = ApiSchemas['PiiColumnFinding'];
export type PiiPolicyReport = ApiSchemas['PiiPolicyReport'];
export type { ParquetColumnSchema, ParquetPreviewResponse };

export interface CopyMaskPolicyReportRequest {
  includedTables?: string[];
  masksByTable?: Record<string, Record<string, MaskStrategy>>;
  exemptions?: Record<string, Record<string, string>>;
}

function projectPath(name: string, suffix: string): string {
  return `/api/v1/projects/${encodeURIComponent(name)}${suffix}`;
}

export const runsApi = {
  previewTable: (name: string, table: string, sampleSize = 10, configOverride?: ProjectConfig) =>
    request<PreviewResponse>(projectPath(name, '/preview'), {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ table, sampleSize, configOverride }),
    }),

  previewConnectedGraph: (
    name: string,
    payload: { rowsPerTable?: number; subsetTables?: string[]; includeChildTables?: boolean } = {}
  ) =>
    request<GraphPreviewResponse>(projectPath(name, '/preview-graph'), {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    }),

  detectPii: (name: string) => request<DetectedPiiColumn[]>(projectPath(name, '/detect-pii')),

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
    request<CopyMaskDryRunPreview>(projectPath(name, '/copy-mask/preview'), {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    }),

  evaluateCopyMaskPolicyReport: (name: string, payload: CopyMaskPolicyReportRequest = {}, signal?: AbortSignal) =>
    request<PiiPolicyReport>(buildApiPath('/api/v1/projects/{project}/copy-mask/policy-report', { project: name }), {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
      signal,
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
      pluginFormats?: string[];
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
    } & CopyMaskResumeFields
  ) =>
    request<RunStatusResponse>(projectPath(name, '/copy-mask'), {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    }),

  startGeneration: (
    name: string,
    payload: {
      formats: ExportFormat[];
      pluginFormats?: string[];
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
      provisionMissingTables?: boolean;
      workers?: number;
      parquetCompression?: ParquetCompressionCodec;
      parquetLogicalTypes?: boolean;
      noManifest?: boolean;
      chaosConfig?: ChaosConfig;
    }
  ) =>
    request<RunStatusResponse>(projectPath(name, '/runs'), {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    }),

  /** Strictly fetches runs belonging ONLY to the specified project. */
  listWorkspaceRuns: async (name: string): Promise<RunStatusResponse[]> => {
    const res = await request<CursorPage<RunStatusResponse> | RunStatusResponse[]>(
      projectPath(name, '/runs?limit=200')
    );
    return Array.isArray(res) ? res : res.data;
  },

  cancelRun: (runId: string) =>
    request<RunStatusResponse>(`/api/v1/runs/${encodeURIComponent(runId)}/cancel`, {
      method: 'POST',
    }),

  previewParquetArtifact: (runId: string, file: string, limit = 100, signal?: AbortSignal) =>
    request<ParquetPreviewResponse>(buildApiPath('/api/v1/runs/{runId}/parquet-preview', { runId }, { file, limit }), {
      signal,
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
      `/api/v1/runs/${encodeURIComponent(runId)}/rollback`,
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
    request<ProfileResponse>(projectPath(name, '/profile/jdbc'), {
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
    if (table?.trim()) fd.append('table', table.trim());
    fd.append('privacy', JSON.stringify(privacy));
    fd.append('options', JSON.stringify(options));
    if (configOverride) fd.append('config', JSON.stringify(configOverride));
    return request<ProfileResponse>(projectPath(name, '/profile/csv'), {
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
    request<ProfileResponse>(projectPath(name, '/profile/import'), {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
      signal,
    }),

  scanPii: (name: string, signal?: AbortSignal) =>
    request<{ findings: PiiFinding[] }>(projectPath(name, '/pii/scan'), {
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
    request<AutoPiiResponse>(projectPath(name, '/pii/apply'), {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    }),

  planSubset: (
    name: string,
    payload: { subset: SubsetConfig; dataSourceId?: string; configOverride?: ProjectConfig | null },
    signal?: AbortSignal
  ) =>
    request<StaticSubsetPlan>(projectPath(name, '/subset/plan'), {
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
    request<SubsetEstimate>(projectPath(name, '/subset/estimate'), {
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
    request<FpePreviewResponse>(projectPath(name, '/mask/fpe-preview'), {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
      signal,
    }),
};
