import {
  buildApiError,
  parseRetryAfterSeconds,
  SdgTimeoutError,
  type ProblemDetail,
} from './errors.js';
import type {
  CheckoutResponse,
  CursorPage,
  LeaseView,
  ProjectSummary,
  RequestOptions,
  RunStatus,
  SdgClientOptions,
  SecretProvidersResponse,
  VendResponse,
  WebhookView,
} from './types.js';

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
            controller!.abort(
              new SdgTimeoutError(`Request timed out after ${effectiveTimeoutMs}ms: ${upperMethod} ${path}`, effectiveTimeoutMs)
            );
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
