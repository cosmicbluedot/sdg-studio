import type {
  CursorPage,
  EphemeralJdbcTarget,
  SaveVendScenarioRequest,
  VendCheckoutResponse,
  VendLeaseView,
  VendOutputFormat,
  VendRefillResponse,
  VendReleaseResponse,
  VendResponse,
  VendScenarioSummary,
} from '../types';
import { buildApiPath, request } from './http';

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

export const vendingAndWebhooksApi = {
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
    return request<VendResponse>(buildApiPath('/api/v1/projects/{project}/vend', { project: workspace }), {
      method: 'POST',
      headers,
      body: JSON.stringify(payload),
    });
  },

  listVendScenarios: (workspace: string) =>
    request<VendScenarioSummary[]>(buildApiPath('/api/v1/projects/{project}/scenarios', { project: workspace })),

  createVendScenario: (workspace: string, payload: SaveVendScenarioRequest) =>
    request<VendScenarioSummary>(buildApiPath('/api/v1/projects/{project}/scenarios', { project: workspace }), {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    }),

  updateVendScenario: (workspace: string, slug: string, payload: SaveVendScenarioRequest) =>
    request<VendScenarioSummary>(
      buildApiPath('/api/v1/projects/{project}/scenarios/{slug}', { project: workspace, slug }),
      {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      }
    ),

  deleteVendScenario: (workspace: string, slug: string) =>
    request<void>(buildApiPath('/api/v1/projects/{project}/scenarios/{slug}', { project: workspace, slug }), {
      method: 'DELETE',
    }),

  refillVendPool: (workspace: string, slug: string, count?: number) =>
    request<VendRefillResponse>(
      buildApiPath('/api/v1/projects/{project}/scenarios/{slug}/refill', { project: workspace, slug }),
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
      buildApiPath('/api/v1/projects/{project}/scenarios/{slug}/checkout', { project: workspace, slug }),
      {
        method: 'POST',
        headers,
        body: JSON.stringify(payload ?? {}),
      }
    );
  },

  listVendLeases: async (workspace: string, scenarioSlug?: string, limit = 100): Promise<VendLeaseView[]> => {
    const page = await request<CursorPage<VendLeaseView>>(
      buildApiPath(
        '/api/v1/projects/{project}/leases',
        { project: workspace },
        { limit, scenario: scenarioSlug }
      )
    );
    return page.data ?? [];
  },

  renewVendLease: (workspace: string, leaseId: string, ttlSeconds?: number) =>
    request<VendLeaseView>(
      buildApiPath('/api/v1/projects/{project}/leases/{leaseId}/renew', { project: workspace, leaseId }),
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
      buildApiPath('/api/v1/projects/{project}/leases/{leaseId}/release', { project: workspace, leaseId }),
      {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload ?? {}),
      }
    ),

  listWebhooks: (project: string) =>
    request<WebhookRecord[]>(buildApiPath('/api/v1/projects/{project}/webhooks', { project })),

  createWebhook: (
    project: string,
    payload: { targetUrl: string; events: string[]; signingSecret?: string; enabled?: boolean }
  ) =>
    request<WebhookRecord>(buildApiPath('/api/v1/projects/{project}/webhooks', { project }), {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
    }),

  deleteWebhook: (project: string, webhookId: string) =>
    request<void>(buildApiPath('/api/v1/projects/{project}/webhooks/{webhookId}', { project, webhookId }), {
      method: 'DELETE',
    }),

  testWebhook: (project: string, webhookId: string) =>
    request<WebhookTestResult>(
      buildApiPath('/api/v1/projects/{project}/webhooks/{webhookId}/test', { project, webhookId }),
      { method: 'POST' }
    ),
};
