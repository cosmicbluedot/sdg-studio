/**
 * Public TypeScript interfaces and endpoint contracts for the SDG Studio Platform API v1.
 */

export interface SdgClientOptions {
  baseUrl: string;
  apiKey?: string;
  bearerToken?: string;
  /** Per-request timeout in milliseconds (default: 30000). Set <= 0 to disable. */
  timeoutMs?: number;
  /** Maximum automatic retries on transient 429/502/503/504 responses for safe requests (default: 2). */
  maxRetries?: number;
  /** Initial exponential backoff delay in milliseconds when Retry-After is absent (default: 200). */
  retryBaseDelayMs?: number;
  /** Maximum backoff delay cap in milliseconds (default: 5000). */
  retryMaxDelayMs?: number;
  fetchImpl?: typeof fetch;
  /** Optional sleep hook (primarily for deterministic unit testing). */
  sleepImpl?: (ms: number) => Promise<void>;
}

export interface RequestOptions {
  idempotencyKey?: string;
  signal?: AbortSignal;
  timeoutMs?: number;
}

export interface EndpointContract {
  readonly method: 'GET' | 'POST' | 'PATCH' | 'PUT' | 'DELETE';
  readonly path: string;
}

/** Canonical list of OpenAPI endpoint templates consumed by {@link SdgClient}. */
export const SDK_ENDPOINT_CONTRACTS: ReadonlyArray<EndpointContract> = Object.freeze([
  { method: 'GET', path: '/api/v1/projects' },
  { method: 'GET', path: '/api/v1/projects/{project}' },
  { method: 'POST', path: '/api/v1/projects' },
  { method: 'PATCH', path: '/api/v1/projects/{project}' },
  { method: 'POST', path: '/api/v1/projects/{project}/clone' },
  { method: 'DELETE', path: '/api/v1/projects/{project}' },
  { method: 'POST', path: '/api/v1/projects/{project}/runs' },
  { method: 'GET', path: '/api/v1/projects/{project}/runs' },
  { method: 'GET', path: '/api/v1/runs/{runId}' },
  { method: 'POST', path: '/api/v1/runs/{runId}/cancel' },
  { method: 'POST', path: '/api/v1/runs/{runId}/rollback' },
  { method: 'POST', path: '/api/v1/projects/{project}/vend' },
  { method: 'POST', path: '/api/v1/projects/{project}/scenarios/{slug}/checkout' },
  { method: 'POST', path: '/api/v1/projects/{project}/leases/{leaseId}/renew' },
  { method: 'POST', path: '/api/v1/projects/{project}/leases/{leaseId}/release' },
  { method: 'GET', path: '/api/v1/projects/{project}/leases' },
  { method: 'GET', path: '/api/v1/projects/{project}/webhooks' },
  { method: 'POST', path: '/api/v1/projects/{project}/webhooks' },
  { method: 'DELETE', path: '/api/v1/projects/{project}/webhooks/{webhookId}' },
  { method: 'POST', path: '/api/v1/projects/{project}/webhooks/{webhookId}/test' },
  { method: 'GET', path: '/api/v1/secrets/providers' },
]);

export interface CursorPage<T> {
  data: T[];
  nextCursor: string | null;
  hasMore: boolean;
  total: number;
}

export interface ProjectSummary {
  name: string;
  dialect: string;
  seed: number;
  ddlFileCount: number;
  tableCount: number;
  dataSourceCount: number;
  sample: boolean;
  version: number;
}

export interface RunStatus {
  runId: string;
  workspace: string;
  triggeredBy?: string;
  status: string;
  startedAt: string;
  finishedAt?: string | null;
  rowsEmitted: number;
  error?: string | null;
  exportedFiles: string[];
}

export interface VendResponse {
  vendId: string;
  workspace: string;
  seed: number;
  durationMs: number;
  format: 'JSON' | 'SQL' | 'CSV';
  qualityPassed: boolean;
  truncated: boolean;
  replayedFromIdempotencyKey: boolean;
  rowCounts: Record<string, number>;
  columns: Record<string, string[]>;
  tables: Record<string, Record<string, unknown>[]>;
  formattedText?: string | null;
  formattedFiles?: Record<string, string> | null;
}

export interface LeaseView {
  leaseId: string;
  scenarioId: string;
  scenarioSlug: string;
  projectName: string;
  status: 'AVAILABLE' | 'CHECKED_OUT' | 'CONSUMED' | 'EXPIRED_PENDING_ROLLBACK';
  seed: number;
  rowCounts: Record<string, number>;
  holder?: string | null;
  manifestRunId?: string | null;
  expiresAt?: string | null;
}

export interface CheckoutResponse {
  lease: LeaseView;
  replayedFromIdempotencyKey: boolean;
  servedFromPool: boolean;
  format: 'JSON' | 'SQL' | 'CSV';
  qualityPassed: boolean;
  columns: Record<string, string[]>;
  tables: Record<string, Record<string, unknown>[]>;
  formattedText?: string | null;
}

export interface WebhookView {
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

export interface SecretProvidersResponse {
  envEnabled: boolean;
  allowedEnvPrefixes: string[];
  fileEnabled: boolean;
  filesBaseDir: string;
  vaultEnabled: boolean;
  awsSecretsEnabled: boolean;
  examples: string[];
}
