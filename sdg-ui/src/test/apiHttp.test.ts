import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ApiConflictError, api } from '../api';
import { withCsrfHeader } from '../api/http';
import type { ProjectConfig } from '../types';

const BASE_CONFIG: ProjectConfig = {
  name: 'demo',
  dialect: 'POSTGRESQL',
  seed: 42,
  defaultRows: 50,
  edgeCaseRate: 0.05,
  chunkCommitSize: 1000,
  ddlFiles: ['schema.sql'],
  tables: {},
};

function makeJsonResponse(body: unknown, status = 200, headers: Record<string, string> = {}) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'content-type': 'application/json', ...headers },
  });
}

describe('API HTTP client: ETag / If-Match, Idempotency-Key, CSRF, and RFC 9457 fallbacks', () => {
  const fetchMock = vi.fn<typeof fetch>();

  beforeEach(() => {
    vi.stubGlobal('fetch', fetchMock);
    fetchMock.mockReset();
    document.cookie = 'XSRF-TOKEN=; expires=Thu, 01 Jan 1970 00:00:00 GMT; path=/';
  });

  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('sends If-Match ETag header on saveConfig and parses X-SDG-Version response header', async () => {
    fetchMock.mockResolvedValueOnce(makeJsonResponse(BASE_CONFIG, 200, { 'X-SDG-Version': '12' }));

    const result = await api.saveConfig('demo', BASE_CONFIG, 11, 'Updated rules');
    expect(result.version).toBe(12);
    expect(result.data.name).toBe('demo');

    const [url, init] = fetchMock.mock.calls[0];
    expect(url).toBe('/api/v1/projects/demo/config?summary=Updated%20rules');
    const headers = new Headers(init?.headers);
    expect(headers.get('If-Match')).toBe('"v11"');
    expect(headers.get('Content-Type')).toBe('application/json');
  });

  it('omits If-Match when force-saving config or YAML with null expectedVersion', async () => {
    fetchMock.mockResolvedValueOnce(makeJsonResponse(BASE_CONFIG, 200, { 'X-SDG-Version': '9' }));

    const result = await api.saveConfigYaml('demo', 'name: demo\nseed: 42\n', null);
    expect(result.version).toBe(9);

    const [url, init] = fetchMock.mock.calls[0];
    expect(url).toBe('/api/v1/projects/demo/config/yaml');
    const headers = new Headers(init?.headers);
    expect(headers.has('If-Match')).toBe(false);
    expect(headers.get('Content-Type')).toBe('text/plain');
  });

  it('returns null version when X-SDG-Version header is absent or non-positive', async () => {
    fetchMock.mockResolvedValueOnce(makeJsonResponse(BASE_CONFIG, 200, { 'X-SDG-Version': '0' }));
    const res = await api.getConfigWithVersion('demo');
    expect(res.version).toBeNull();
  });

  it('attaches trimmed Idempotency-Key on vendStateless and omits blank keys', async () => {
    fetchMock.mockResolvedValueOnce(
      makeJsonResponse({
        vendId: 'v-1',
        project: 'demo',
        seed: 7,
        format: 'JSON',
        rowCounts: { ACCOUNTS: 1 },
        tables: {},
        durationMs: 12,
        replayedFromIdempotencyKey: false,
        truncated: false,
      })
    );

    await api.vendStateless('demo', { rowsPerTable: 1, format: 'JSON' }, '  req-key-42  ');
    const [, init1] = fetchMock.mock.calls[0];
    expect(new Headers(init1?.headers).get('Idempotency-Key')).toBe('req-key-42');

    fetchMock.mockResolvedValueOnce(
      makeJsonResponse({
        vendId: 'v-2',
        project: 'demo',
        seed: 8,
        format: 'JSON',
        rowCounts: {},
        tables: {},
        durationMs: 9,
        replayedFromIdempotencyKey: false,
        truncated: false,
      })
    );
    await api.vendStateless('demo', { rowsPerTable: 1 }, '   ');
    const [, init2] = fetchMock.mock.calls[1];
    expect(new Headers(init2?.headers).has('Idempotency-Key')).toBe(false);
  });

  it('falls back cleanly through RFC 9457 detail -> message -> error -> HTTP statusText', async () => {
    fetchMock.mockResolvedValueOnce(makeJsonResponse({ message: 'Legacy error message' }, 422));
    await expect(api.getSchema('demo')).rejects.toThrow('Legacy error message');

    fetchMock.mockResolvedValueOnce(makeJsonResponse({ error: 'Bad Request Error' }, 400));
    await expect(api.getSchema('demo')).rejects.toThrow('Bad Request Error');

    fetchMock.mockResolvedValueOnce(
      new Response('plain text failure', { status: 503, statusText: 'Service Unavailable' })
    );
    await expect(api.getSchema('demo')).rejects.toThrow('503 Service Unavailable');
  });

  it('propagates ApiConflictError and sdg:unauthorized from requestWithVersion endpoints', async () => {
    const unauthorizedListener = vi.fn();
    window.addEventListener('sdg:unauthorized', unauthorizedListener);
    fetchMock.mockResolvedValueOnce(makeJsonResponse({ detail: 'Token expired' }, 401));
    await expect(api.getConfigWithVersion('demo')).rejects.toThrow('Token expired');
    expect(unauthorizedListener).toHaveBeenCalledTimes(1);
    window.removeEventListener('sdg:unauthorized', unauthorizedListener);

    fetchMock.mockResolvedValueOnce(
      makeJsonResponse({ detail: 'Concurrent edit', currentVersion: 4, expectedVersion: 3 }, 409)
    );
    await expect(api.saveConfigYaml('demo', 'seed: 1', 3)).rejects.toBeInstanceOf(ApiConflictError);
  });

  it('withCsrfHeader exempts safe methods and preserves explicit X-XSRF-TOKEN headers', () => {
    document.cookie = 'XSRF-TOKEN=cookie%20token; path=/';

    const getInit = withCsrfHeader({ method: 'GET' });
    expect(getInit?.headers).toBeUndefined();

    const postInit = withCsrfHeader({ method: 'POST', headers: { 'Content-Type': 'application/json' } });
    expect(new Headers(postInit?.headers).get('X-XSRF-TOKEN')).toBe('cookie token');

    const explicitInit = withCsrfHeader({
      method: 'PUT',
      headers: { 'X-XSRF-TOKEN': 'caller-supplied' },
    });
    expect(new Headers(explicitInit?.headers).get('X-XSRF-TOKEN')).toBe('caller-supplied');
  });
});
