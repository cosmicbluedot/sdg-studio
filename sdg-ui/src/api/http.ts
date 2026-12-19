import type { ApiPath, ProblemDetail } from '../generated/openapi-types';

function readCsrfTokenCookie(): string | null {
  try {
    const match = document.cookie.match(/(?:^|;\s*)XSRF-TOKEN=([^;]+)/);
    return match ? decodeURIComponent(match[1]) : null;
  } catch {
    return null;
  }
}

export function withCsrfHeader(init?: RequestInit): RequestInit | undefined {
  const method = (init?.method ?? 'GET').toUpperCase();
  if (method === 'GET' || method === 'HEAD' || method === 'OPTIONS') return init;
  const token = readCsrfTokenCookie();
  if (!token) return init;
  const headers = new Headers(init?.headers ?? {});
  if (!headers.has('X-XSRF-TOKEN')) {
    headers.set('X-XSRF-TOKEN', token);
  }
  return { ...init, headers };
}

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

/**
 * Safely interpolates an OpenAPI 3.1 path template (validated against generated {@link ApiPath})
 * and optional query string parameters.
 */
export function buildApiPath<P extends ApiPath>(
  template: P,
  pathParams?: Record<string, string | number>,
  queryParams?: Record<string, string | number | boolean | undefined | null>
): string {
  let resolved: string = template;
  if (pathParams) {
    for (const [k, v] of Object.entries(pathParams)) {
      resolved = resolved.replace(`{${k}}`, encodeURIComponent(String(v)));
    }
  }
  if (queryParams) {
    const qs = new URLSearchParams();
    for (const [k, v] of Object.entries(queryParams)) {
      if (v !== undefined && v !== null && String(v) !== '') {
        qs.set(k, String(v));
      }
    }
    const str = qs.toString();
    if (str) resolved += `?${str}`;
  }
  return resolved;
}

async function parseErrorAndThrow(res: Response): Promise<never> {
  let msg = `${res.status} ${res.statusText}`;
  let currentVersion: number | null = null;
  let expectedVersion: number | null = null;
  try {
    const body = (await res.json()) as ProblemDetail & {
      message?: string;
      error?: string;
      currentVersion?: number;
      expectedVersion?: number;
    };
    if (body?.detail) msg = body.detail;
    else if (body?.message) msg = body.message;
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

export async function request<T>(url: string, init?: RequestInit): Promise<T> {
  const res = await fetch(url, withCsrfHeader(init));
  if (!res.ok) {
    if (res.status === 401 && !url.startsWith('/api/auth/me') && typeof window !== 'undefined') {
      window.dispatchEvent(new CustomEvent('sdg:unauthorized'));
    }
    await parseErrorAndThrow(res);
  }
  if (res.status === 204) {
    return undefined as T;
  }
  const ct = res.headers.get('content-type') ?? '';
  if (ct.includes('application/json') || ct.includes('+json')) {
    return (await res.json()) as T;
  }
  return (await res.text()) as unknown as T;
}

export async function requestWithVersion<T>(
  url: string,
  init?: RequestInit
): Promise<{ data: T; version: number | null }> {
  const res = await fetch(url, withCsrfHeader(init));
  if (!res.ok) {
    if (res.status === 401 && !url.startsWith('/api/auth/me') && typeof window !== 'undefined') {
      window.dispatchEvent(new CustomEvent('sdg:unauthorized'));
    }
    await parseErrorAndThrow(res);
  }
  const verHdr = res.headers.get('X-SDG-Version');
  const parsed = verHdr ? Number(verHdr) : Number.NaN;
  const version = Number.isFinite(parsed) && parsed > 0 ? parsed : null;
  const ct = res.headers.get('content-type') ?? '';
  const data =
    ct.includes('application/json') || ct.includes('+json')
      ? ((await res.json()) as T)
      : ((await res.text()) as unknown as T);
  return { data, version };
}
