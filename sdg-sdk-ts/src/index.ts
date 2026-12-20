/**
 * Zero-dependency typed TypeScript client for the SDG Studio Platform API v1.
 * Compatible with Node 18+, Deno, Bun, and modern browsers using the standard Fetch API.
 */

export interface SdgClientOptions {
  baseUrl: string;
  apiKey?: string;
  bearerToken?: string;
  fetchImpl?: typeof fetch;
}

export interface FieldError {
  field: string;
  message: string;
  rejectedValue?: unknown;
}

export interface ProblemDetail {
  type?: string;
  title?: string;
  status?: number;
  detail?: string;
  code?: string;
  requestId?: string;
  fieldErrors?: FieldError[];
  currentVersion?: number;
  expectedVersion?: number;
}

export class SdgApiError extends Error {
  readonly status: number;
  readonly code: string;
  readonly requestId?: string;
  readonly fieldErrors: FieldError[];
  readonly problem?: ProblemDetail;

  constructor(status: number, message: string, problem?: ProblemDetail) {
    super(message);
    this.name = 'SdgApiError';
    this.status = status;
    this.code = problem?.code ?? `http_${status}`;
    this.requestId = problem?.requestId;
    this.fieldErrors = problem?.fieldErrors ?? [];
    this.problem = problem;
  }
}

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

/**
 * Verifies an outbound SDG Studio webhook {@code X-SDG-Signature: sha256=<hex>} header
 * using Web Crypto HMAC-SHA256 and constant-time digest comparison (zero dependencies).
 */
export async function verifyWebhookSignature(
  signingSecret: string,
  timestampHeader: string,
  rawBody: string,
  signatureHeader: string
): Promise<boolean> {
  if (!signingSecret || !timestampHeader || !signatureHeader?.startsWith('sha256=')) {
    return false;
  }
  const providedHex = signatureHeader.slice('sha256='.length).trim().toLowerCase();
  if (providedHex.length !== 64 || !/^[0-9a-f]+$/.test(providedHex)) {
    return false;
  }
  const encoder = new TextEncoder();
  const key = await globalThis.crypto.subtle.importKey(
    'raw',
    encoder.encode(signingSecret),
    { name: 'HMAC', hash: 'SHA-256' },
    false,
    ['sign']
  );
  const sigBuf = await globalThis.crypto.subtle.sign(
    'HMAC',
    key,
    encoder.encode(`${timestampHeader}.${rawBody}`)
  );
  const expectedHex = Array.from(new Uint8Array(sigBuf))
    .map((b) => b.toString(16).padStart(2, '0'))
    .join('');

  let diff = 0;
  for (let i = 0; i < expectedHex.length; i++) {
    diff |= expectedHex.charCodeAt(i) ^ providedHex.charCodeAt(i);
  }
  return diff === 0;
}

export interface RequestOptions {
  idempotencyKey?: string;
  signal?: AbortSignal;
}

export class SdgClient {
  private readonly baseUrl: string;
  private readonly apiKey?: string;
  private readonly bearerToken?: string;
  private readonly fetchImpl: typeof fetch;

  constructor(options: SdgClientOptions) {
    let base = options.baseUrl;
    while (base.endsWith('/')) {
      base = base.slice(0, -1);
    }
    this.baseUrl = base;
    this.apiKey = options.apiKey;
    this.bearerToken = options.bearerToken;
    this.fetchImpl = options.fetchImpl ?? globalThis.fetch.bind(globalThis);
  }

  private async request<T>(
    method: string,
    path: string,
    body?: unknown,
    opts?: RequestOptions,
    extraHeaders?: Record<string, string>
  ): Promise<T> {
    const headers: Record<string, string> = {
      Accept: 'application/json, application/problem+json',
      ...extraHeaders,
    };
    if (this.apiKey) headers['X-SDG-API-Key'] = this.apiKey;
    else if (this.bearerToken) headers.Authorization = `Bearer ${this.bearerToken}`;
    if (opts?.idempotencyKey) headers['Idempotency-Key'] = opts.idempotencyKey;
    if (body !== undefined) headers['Content-Type'] = 'application/json';

    const res = await this.fetchImpl(`${this.baseUrl}${path}`, {
      method,
      headers,
      body: body !== undefined ? JSON.stringify(body) : undefined,
      signal: opts?.signal,
    });
    if (!res.ok) {
      let problem: ProblemDetail | undefined;
      try {
        problem = (await res.json()) as ProblemDetail;
      } catch {
        // leave undefined
      }
      const msg = problem?.detail ?? `${res.status} ${res.statusText}`;
      throw new SdgApiError(res.status, msg, problem);
    }
    if (res.status === 204) return undefined as T;
    return (await res.json()) as T;
  }

  readonly projects = {
    list: (params?: { cursor?: string; limit?: number }) => {
      const qs = new URLSearchParams();
      if (params?.cursor) qs.set('cursor', params.cursor);
      if (params?.limit != null) qs.set('limit', String(params.limit));
      const suffix = qs.size > 0 ? `?${qs.toString()}` : '';
      return this.request<CursorPage<ProjectSummary>>('GET', `/api/v1/projects${suffix}`);
    },
    get: (project: string) =>
      this.request<ProjectSummary>('GET', `/api/v1/projects/${encodeURIComponent(project)}`),
    create: (payload: { name: string; dialect?: string; seed?: number; defaultRows?: number }) =>
      this.request<ProjectSummary>('POST', '/api/v1/projects', payload),
    rename: (project: string, name: string) =>
      this.request<ProjectSummary>('PATCH', `/api/v1/projects/${encodeURIComponent(project)}`, { name }),
    clone: (project: string, targetName: string) =>
      this.request<ProjectSummary>('POST', `/api/v1/projects/${encodeURIComponent(project)}/clone`, { targetName }),
    delete: (project: string) =>
      this.request<void>('DELETE', `/api/v1/projects/${encodeURIComponent(project)}`),
  };

  readonly runs = {
    start: (project: string, payload?: Record<string, unknown>, opts?: RequestOptions) =>
      this.request<RunStatus>('POST', `/api/v1/projects/${encodeURIComponent(project)}/runs`, payload ?? {}, opts),
    list: (project: string, params?: { cursor?: string; limit?: number }) => {
      const qs = new URLSearchParams();
      if (params?.cursor) qs.set('cursor', params.cursor);
      if (params?.limit != null) qs.set('limit', String(params.limit));
      const suffix = qs.size > 0 ? `?${qs.toString()}` : '';
      return this.request<CursorPage<RunStatus>>('GET', `/api/v1/projects/${encodeURIComponent(project)}/runs${suffix}`);
    },
    get: (runId: string) =>
      this.request<RunStatus>('GET', `/api/v1/runs/${encodeURIComponent(runId)}`),
    cancel: (runId: string) =>
      this.request<RunStatus>('POST', `/api/v1/runs/${encodeURIComponent(runId)}/cancel`),
    rollback: (runId: string, payload: Record<string, unknown>) =>
      this.request<Record<string, unknown>>('POST', `/api/v1/runs/${encodeURIComponent(runId)}/rollback`, payload),
    waitForCompletion: async (runId: string, pollIntervalMs = 500, timeoutMs = 300_000): Promise<RunStatus> => {
      const deadline = Date.now() + timeoutMs;
      while (true) {
        const status = await this.runs.get(runId);
        if (!['PENDING', 'RUNNING', 'CANCELLING'].includes(status.status)) return status;
        if (Date.now() > deadline) throw new Error(`Timed out waiting for run ${runId}`);
        await new Promise((r) => setTimeout(r, pollIntervalMs));
      }
    },
  };

  readonly vending = {
    vend: (project: string, payload?: Record<string, unknown>, opts?: RequestOptions) =>
      this.request<VendResponse>('POST', `/api/v1/projects/${encodeURIComponent(project)}/vend`, payload ?? {}, opts),
    checkout: (project: string, slug: string, payload?: Record<string, unknown>, opts?: RequestOptions) =>
      this.request<CheckoutResponse>(
        'POST',
        `/api/v1/projects/${encodeURIComponent(project)}/scenarios/${encodeURIComponent(slug)}/checkout`,
        payload ?? {},
        opts
      ),
    renew: (project: string, leaseId: string, ttlSeconds?: number) =>
      this.request<LeaseView>(
        'POST',
        `/api/v1/projects/${encodeURIComponent(project)}/leases/${encodeURIComponent(leaseId)}/renew`,
        ttlSeconds != null ? { ttlSeconds } : {}
      ),
    release: (project: string, leaseId: string, payload?: Record<string, unknown>) =>
      this.request<Record<string, unknown>>(
        'POST',
        `/api/v1/projects/${encodeURIComponent(project)}/leases/${encodeURIComponent(leaseId)}/release`,
        payload ?? {}
      ),
    listLeases: (project: string, params?: { scenario?: string; cursor?: string; limit?: number }) => {
      const qs = new URLSearchParams();
      if (params?.scenario) qs.set('scenario', params.scenario);
      if (params?.cursor) qs.set('cursor', params.cursor);
      if (params?.limit != null) qs.set('limit', String(params.limit));
      const suffix = qs.size > 0 ? `?${qs.toString()}` : '';
      return this.request<CursorPage<LeaseView>>('GET', `/api/v1/projects/${encodeURIComponent(project)}/leases${suffix}`);
    },
  };

  readonly webhooks = {
    list: (project: string) =>
      this.request<WebhookView[]>('GET', `/api/v1/projects/${encodeURIComponent(project)}/webhooks`),
    create: (project: string, payload: { targetUrl: string; events: string[]; signingSecret?: string; enabled?: boolean }) =>
      this.request<WebhookView>('POST', `/api/v1/projects/${encodeURIComponent(project)}/webhooks`, payload),
    delete: (project: string, webhookId: string) =>
      this.request<void>('DELETE', `/api/v1/projects/${encodeURIComponent(project)}/webhooks/${encodeURIComponent(webhookId)}`),
    test: (project: string, webhookId: string) =>
      this.request<Record<string, unknown>>(
        'POST',
        `/api/v1/projects/${encodeURIComponent(project)}/webhooks/${encodeURIComponent(webhookId)}/test`
      ),
  };

  readonly security = {
    listSecretProviders: () => this.request<SecretProvidersResponse>('GET', '/api/v1/secrets/providers'),
  };
}
