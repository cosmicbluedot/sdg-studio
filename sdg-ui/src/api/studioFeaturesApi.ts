import type {
  CompileRuleRequest,
  CompileRuleResponse,
  LivePreviewRequest,
  LivePreviewResult,
  LiveViewsIntrospectRequest,
  LiveViewsIntrospectResponse,
  MicroPreviewRequest,
  MicroPreviewResult,
  PlanShardsRequest,
  PreviewViolation,
  ProvisionPlan,
  ProvisionResult,
  ShardAllocation,
  ShardMode,
  ShardPhase,
  ShardPlanResponse,
  TargetSchemaApplyRequest,
  TargetSchemaPlanRequest,
  ViewAnalyzeRequest,
  ViewAnalyzeResponse,
} from '../types/studioFeatureTypes';
import type { WarehouseDdlRequest, WarehouseDdlResponse } from '../types/schemaTypes';
import { buildApiPath, request } from './http';

export type {
  CompileRuleRequest,
  CompileRuleResponse,
  MicroPreviewRequest,
  MicroPreviewResult,
  PlanShardsRequest,
  PreviewViolation,
  ShardAllocation,
  ShardMode,
  ShardPhase,
  ShardPlanResponse,
};

const JSON_HEADERS = { 'Content-Type': 'application/json' } as const;

export const studioFeaturesApi = {
  livePreview: (project: string, req: LivePreviewRequest = {}, signal?: AbortSignal): Promise<LivePreviewResult> =>
    request<LivePreviewResult>(buildApiPath('/api/v1/projects/{project}/preview/live', { project }), {
      method: 'POST',
      headers: JSON_HEADERS,
      body: JSON.stringify(req),
      signal,
    }),

  microPreview: (project: string, req: MicroPreviewRequest, signal?: AbortSignal): Promise<MicroPreviewResult> =>
    request<MicroPreviewResult>(buildApiPath('/api/v1/projects/{project}/preview/micro', { project }), {
      method: 'POST',
      headers: JSON_HEADERS,
      body: JSON.stringify(req),
      signal,
    }),

  planShards: (project: string, req: PlanShardsRequest = {}, signal?: AbortSignal): Promise<ShardPlanResponse> =>
    request<ShardPlanResponse>(buildApiPath('/api/v1/projects/{project}/runs/plan-shards', { project }), {
      method: 'POST',
      headers: JSON_HEADERS,
      body: JSON.stringify(req),
      signal,
    }),

  analyzeSqlView: (project: string, req: ViewAnalyzeRequest, signal?: AbortSignal): Promise<ViewAnalyzeResponse> =>
    request<ViewAnalyzeResponse>(buildApiPath('/api/v1/projects/{project}/views/analyze', { project }), {
      method: 'POST',
      headers: JSON_HEADERS,
      body: JSON.stringify(req),
      signal,
    }),

  introspectLiveViews: (
    project: string,
    req: LiveViewsIntrospectRequest,
    signal?: AbortSignal
  ): Promise<LiveViewsIntrospectResponse> =>
    request<LiveViewsIntrospectResponse>(
      buildApiPath('/api/v1/projects/{project}/views/introspect-live', { project }),
      {
        method: 'POST',
        headers: JSON_HEADERS,
        body: JSON.stringify(req),
        signal,
      }
    ),

  planTargetSchema: (project: string, req: TargetSchemaPlanRequest, signal?: AbortSignal): Promise<ProvisionPlan> =>
    request<ProvisionPlan>(buildApiPath('/api/v1/projects/{project}/target-schema/plan', { project }), {
      method: 'POST',
      headers: JSON_HEADERS,
      body: JSON.stringify(req),
      signal,
    }),

  applyTargetSchema: (project: string, req: TargetSchemaApplyRequest, signal?: AbortSignal): Promise<ProvisionResult> =>
    request<ProvisionResult>(buildApiPath('/api/v1/projects/{project}/target-schema/apply', { project }), {
      method: 'POST',
      headers: JSON_HEADERS,
      body: JSON.stringify(req),
      signal,
    }),

  compileRule: (project: string, req: CompileRuleRequest, signal?: AbortSignal): Promise<CompileRuleResponse> =>
    request<CompileRuleResponse>(buildApiPath('/api/v1/projects/{project}/rules/compile', { project }), {
      method: 'POST',
      headers: JSON_HEADERS,
      body: JSON.stringify(req),
      signal,
    }),

  generateWarehouseDdl: (
    project: string,
    req: WarehouseDdlRequest,
    signal?: AbortSignal
  ): Promise<WarehouseDdlResponse> =>
    request<WarehouseDdlResponse>(buildApiPath('/api/v1/projects/{project}/warehouse-ddl', { project }), {
      method: 'POST',
      headers: JSON_HEADERS,
      body: JSON.stringify(req),
      signal,
    }),
};
