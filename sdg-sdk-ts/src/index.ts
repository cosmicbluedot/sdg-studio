/**
 * Zero-dependency typed TypeScript client for the SDG Studio Platform API v1.
 * Compatible with Node 18+, Deno, Bun, and modern browsers using the standard Fetch API.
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

/** Base class for all SDG Studio SDK errors. */
export class SdgError extends Error {
  constructor(message: string, options?: ErrorOptions) {
    super(message, options);
    this.name = new.target.name;
    Object.setPrototypeOf(this, new.target.prototype);
  }
}

/** Raised when an HTTP request or run polling exceeds the configured timeout. */
export class SdgTimeoutError extends SdgError {
  readonly timeoutMs?: number;

  constructor(message: string, timeoutMs?: number, options?: ErrorOptions) {
    super(message, options);
    this.timeoutMs = timeoutMs;
  }
}

/** Raised when the SDG Studio API returns a non-2xx RFC 9457 ProblemDetail response. */
export class SdgApiError extends SdgError {
  readonly status: number;
  readonly code: string;
  readonly requestId?: string;
  readonly fieldErrors: FieldError[];
  readonly problem?: ProblemDetail;
  readonly retryAfter?: number;

  constructor(status: number, message: string, problem?: ProblemDetail, retryAfter?: number) {
    super(message);
    this.status = status;
    this.code = problem?.code ?? `http_${status}`;
    this.requestId = problem?.requestId;
    this.fieldErrors = problem?.fieldErrors ?? [];
    this.problem = problem;
    this.retryAfter = retryAfter;
  }
}

/** Raised on HTTP 401 Unauthorized or 403 Forbidden responses. */
export class SdgAuthenticationError extends SdgApiError {}

/** Raised on HTTP 404 Not Found responses. */
export class SdgNotFoundError extends SdgApiError {}

/** Raised on HTTP 400 Bad Request or 422 Unprocessable Entity responses. */
export class SdgValidationError extends SdgApiError {}

/** Raised on HTTP 429 Too Many Requests responses with optional parsed Retry-After (seconds). */
export class SdgRateLimitError extends SdgApiError {
  constructor(status: number, message: string, problem?: ProblemDetail, retryAfter?: number) {
    super(status, message, problem, retryAfter);
  }
}

/** Raised on HTTP 5xx server error responses. */
export class SdgServerError extends SdgApiError {}

function buildApiError(
  status: number,
  message: string,
  problem?: ProblemDetail,
  retryAfter?: number
): SdgApiError {
  if (status === 401 || status === 403) {
    return new SdgAuthenticationError(status, message, problem, retryAfter);
  }
  if (status === 404) {
    return new SdgNotFoundError(status, message, problem, retryAfter);
  }
  if (status === 400 || status === 422) {
    return new SdgValidationError(status, message, problem, retryAfter);
  }
  if (status === 429) {
    return new SdgRateLimitError(status, message, problem, retryAfter);
  }
  if (status >= 500 && status <= 599) {
    return new SdgServerError(status, message, problem, retryAfter);
  }
  return new SdgApiError(status, message, problem, retryAfter);
}

/** Parses a standard HTTP Retry-After header (delta-seconds or HTTP-date) into non-negative seconds. */
export function parseRetryAfterSeconds(headerValue: string | null | undefined, nowMs = Date.now()): number | undefined {
  if (!headerValue) return undefined;
  const trimmed = headerValue.trim();
  if (!trimmed) return undefined;
  if (/^\d+(?:\.\d+)?$/.test(trimmed)) {
    const secs = Number(trimmed);
    return Number.isFinite(secs) && secs >= 0 ? secs : undefined;
  }
  const parsedDate = Date.parse(trimmed);
  if (!Number.isNaN(parsedDate)) {
    return Math.max(0, (parsedDate - nowMs) / 1000);
  }
  return undefined;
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
  timeoutMs?: number;
}

const RETRYABLE_STATUSES = new Set([429, 502, 503, 504]);
const IDEMPOTENT_METHODS = new Set(['GET', 'HEAD', 'OPTIONS', 'PUT', 'DELETE']);

export class SdgClient {
  private readonly baseUrl: string;
  private readonly apiKey?: string;
  private readonly bearerToken?: string;
  private readonly timeoutMs: number;
  private readonly maxRetries: number;
  private readonly retryBaseDelayMs: number;
  private readonly retryMaxDelayMs: number;
  private readonly fetchImpl: typeof fetch;
  private readonly sleepImpl: (ms: number) => Promise<void>;

  constructor(options: SdgClientOptions) {
    let base = options.baseUrl;
    while (base.endsWith('/')) {
      base = base.slice(0, -1);
    }
    this.baseUrl = base;
    this.apiKey = options.apiKey;
    this.bearerToken = options.bearerToken;
    this.timeoutMs = options.timeoutMs ?? 30_000;
    this.maxRetries = Math.max(0, options.maxRetries ?? 2);
    this.retryBaseDelayMs = Math.max(0, options.retryBaseDelayMs ?? 200);
    this.retryMaxDelayMs = Math.max(0, options.retryMaxDelayMs ?? 5_000);
    this.fetchImpl = options.fetchImpl ?? globalThis.fetch.bind(globalThis);
    this.sleepImpl = options.sleepImpl ?? ((ms) => new Promise((resolve) => setTimeout(resolve, ms)));
  }

  private async sleepWithAbort(ms: number, signal?: AbortSignal): Promise<void> {
    if (signal?.aborted) {
      throw signal.reason instanceof Error ? signal.reason : new DOMException('Request aborted', 'AbortError');
    }
    if (ms <= 0) return;
    if (!signal) {
      await this.sleepImpl(ms);
      return;
    }
    await new Promise<void>((resolve, reject) => {
      const onAbort = () => {
        reject(signal.reason instanceof Error ? signal.reason : new DOMException('Request aborted', 'AbortError'));
      };
      signal.addEventListener('abort', onAbort, { once: true });
      this.sleepImpl(ms).then(
        () => {
          signal.removeEventListener('abort', onAbort);
          resolve();
        },
        (err) => {
          signal.removeEventListener('abort', onAbort);
          reject(err);
        }
      );
    });
  }

  private async request<T>(
    method: string,
    path: string,
    body?: unknown,
    opts?: RequestOptions,
    extraHeaders?: Record<string, string>
  ): Promise<T> {
    const upperMethod = method.toUpperCase();
    const headers: Record<string, string> = {
      Accept: 'application/json, application/problem+json',
      ...extraHeaders,
    };
    if (this.apiKey) headers['X-SDG-API-Key'] = this.apiKey;
    else if (this.bearerToken) headers.Authorization = `Bearer ${this.bearerToken}`;
    const trimmedIdem = opts?.idempotencyKey?.trim();
    if (trimmedIdem) headers['Idempotency-Key'] = trimmedIdem;
    if (body !== undefined) headers['Content-Type'] = 'application/json';

    const canRetry = IDEMPOTENT_METHODS.has(upperMethod) || Boolean(trimmedIdem);
    const effectiveTimeoutMs = opts?.timeoutMs ?? this.timeoutMs;
    const serializedBody = body !== undefined ? JSON.stringify(body) : undefined;
    const url = `${this.baseUrl}${path}`;

    for (let attempt = 0; ; attempt++) {
      const callerSignal = opts?.signal;
      let controller: AbortController | undefined;
      let timer: ReturnType<typeof setTimeout> | undefined;
      let timedOut = false;
      let onCallerAbort: (() => void) | undefined;
      let signalToUse: AbortSignal | undefined = callerSignal;

      if (effectiveTimeoutMs > 0) {
        if (callerSignal?.aborted) {
          signalToUse = callerSignal;
        } else {
          controller = new AbortController();
          if (callerSignal) {
            onCallerAbort = () => controller!.abort(callerSignal.reason);
            callerSignal.addEventListener('abort', onCallerAbort, { once: true });
          }
          timer = setTimeout(() => {
            timedOut = true;
            controller!.abort(new SdgTimeoutError(`Request timed out after ${effectiveTimeoutMs}ms: ${upperMethod} ${path}`, effectiveTimeoutMs));
          }, effectiveTimeoutMs);
          signalToUse = controller.signal;
        }
      }

      let res: Response;
      try {
        res = await this.fetchImpl(url, {
          method: upperMethod,
          headers,
          body: serializedBody,
          signal: signalToUse,
        });
      } catch (err) {
        if (timedOut && !callerSignal?.aborted) {
          throw new SdgTimeoutError(
            `Request timed out after ${effectiveTimeoutMs}ms: ${upperMethod} ${path}`,
            effectiveTimeoutMs,
            { cause: err }
          );
        }
        throw err;
      } finally {
        if (timer !== undefined) clearTimeout(timer);
        if (callerSignal && onCallerAbort) {
          callerSignal.removeEventListener('abort', onCallerAbort);
        }
      }

      if (!res.ok) {
        const retryAfterSec = parseRetryAfterSeconds(res.headers?.get('Retry-After'));
        if (canRetry && attempt < this.maxRetries && RETRYABLE_STATUSES.has(res.status)) {
          try {
            await res.body?.cancel();
          } catch {
            // ignore stream cancel errors
          }
          const delayMs =
            retryAfterSec !== undefined
              ? Math.min(this.retryMaxDelayMs, Math.max(0, Math.round(retryAfterSec * 1000)))
              : Math.min(this.retryMaxDelayMs, Math.round(this.retryBaseDelayMs * 2 ** attempt));
          await this.sleepWithAbort(delayMs, callerSignal);
          continue;
        }

        let problem: ProblemDetail | undefined;
        try {
          problem = (await res.json()) as ProblemDetail;
        } catch {
          // leave undefined
        }
        const msg = problem?.detail ?? `${res.status} ${res.statusText}`;
        throw buildApiError(res.status, msg, problem, retryAfterSec);
      }
      if (res.status === 204) return undefined as T;
      return (await res.json()) as T;
    }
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
    create: (payload: { name: string; dialect?: string; seed?: number; defaultRows?: number }, opts?: RequestOptions) =>
      this.request<ProjectSummary>('POST', '/api/v1/projects', payload, opts),
    rename: (project: string, name: string, opts?: RequestOptions) =>
      this.request<ProjectSummary>('PATCH', `/api/v1/projects/${encodeURIComponent(project)}`, { name }, opts),
    clone: (project: string, targetName: string, opts?: RequestOptions) =>
      this.request<ProjectSummary>('POST', `/api/v1/projects/${encodeURIComponent(project)}/clone`, { targetName }, opts),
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
        if (Date.now() > deadline) {
          throw new SdgTimeoutError(`Timed out waiting for run ${runId}`, timeoutMs);
        }
        await this.sleepImpl(pollIntervalMs);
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
