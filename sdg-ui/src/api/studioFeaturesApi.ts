import type {
  LivePreviewRequest,
  LivePreviewResult,
  LiveViewsIntrospectRequest,
  LiveViewsIntrospectResponse,
  ProvisionPlan,
  ProvisionResult,
  TargetSchemaApplyRequest,
  TargetSchemaPlanRequest,
  ViewAnalyzeRequest,
  ViewAnalyzeResponse,
} from '../types/studioFeatureTypes';
import { buildApiPath, request } from './http';

const JSON_HEADERS = { 'Content-Type': 'application/json' } as const;

export const studioFeaturesApi = {
  livePreview: (project: string, req: LivePreviewRequest = {}, signal?: AbortSignal): Promise<LivePreviewResult> =>
    request<LivePreviewResult>(buildApiPath('/api/v1/projects/{project}/preview/live', { project }), {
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
};
