import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ApiConflictError, api } from '../api';

function jsonResponse(body: unknown, status = 200, headers: Record<string, string> = {}) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'content-type': 'application/json', ...headers },
  });
}

describe('api client', () => {
  const fetchMock = vi.fn<typeof fetch>();

  beforeEach(() => {
    vi.stubGlobal('fetch', fetchMock);
    fetchMock.mockReset();
    document.cookie = 'XSRF-TOKEN=; expires=Thu, 01 Jan 1970 00:00:00 GMT; path=/';
  });

  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('prefers RFC 9457 detail when throwing on problem+json error', async () => {
    fetchMock.mockResolvedValueOnce(
      jsonResponse(
        {
          type: 'urn:sdg:error:not_found',
          title: 'Not Found',
          status: 404,
          detail: 'Project "missing" does not exist',
          message: 'fallback message',
        },
        404,
        { 'content-type': 'application/problem+json' }
      )
    );

    await expect(api.getSchema('missing')).rejects.toThrow('Project "missing" does not exist');
  });

  it('throws ApiConflictError with version metadata on 409', async () => {
    fetchMock.mockResolvedValueOnce(
      jsonResponse({ detail: 'Version mismatch', currentVersion: 7, expectedVersion: 5 }, 409, {
        'content-type': 'application/problem+json',
      })
    );

    let caught: unknown;
    try {
      await api.saveConfig(
        'demo',
        {
          name: 'demo',
          dialect: 'POSTGRESQL',
          seed: 1,
          defaultRows: 10,
          edgeCaseRate: 0,
          chunkCommitSize: 1000,
          ddlFiles: [],
          tables: {},
        },
        5
      );
    } catch (err) {
      caught = err;
    }
    expect(caught).toBeInstanceOf(ApiConflictError);
    expect((caught as ApiConflictError).currentVersion).toBe(7);
    expect((caught as ApiConflictError).expectedVersion).toBe(5);
  });

  it('handles 204 No Content and attaches X-XSRF-TOKEN on mutating requests', async () => {
    document.cookie = 'XSRF-TOKEN=tok-abc-123; path=/';
    fetchMock.mockResolvedValueOnce(new Response(null, { status: 204 }));

    const result = await api.deleteWorkspace('demo');
    expect(result).toBeUndefined();

    const [, init] = fetchMock.mock.calls[0];
    const headers = new Headers(init?.headers);
    expect(headers.get('X-XSRF-TOKEN')).toBe('tok-abc-123');
  });

  it('parses structured +json responses and dispatches sdg:unauthorized on 401', async () => {
    fetchMock.mockResolvedValueOnce(
      jsonResponse(
        { data: [{ name: 'alpha', dialect: 'POSTGRESQL' }], nextCursor: null, hasMore: false, total: 1 },
        200,
        {
          'content-type': 'application/vnd.sdg+json',
        }
      )
    );
    const list = await api.listWorkspaces();
    expect(list).toHaveLength(1);
    expect(list[0].name).toBe('alpha');
    expect(fetchMock.mock.calls[0][0]).toBe('/api/v1/projects?limit=200');

    const listener = vi.fn();
    window.addEventListener('sdg:unauthorized', listener);
    fetchMock.mockResolvedValueOnce(jsonResponse({ detail: 'Unauthorized' }, 401));
    await expect(api.listWorkspaces()).rejects.toThrow('Unauthorized');
    expect(listener).toHaveBeenCalledTimes(1);
    window.removeEventListener('sdg:unauthorized', listener);
  });

  it('does not dispatch sdg:unauthorized for /api/auth/me probe', async () => {
    const listener = vi.fn();
    window.addEventListener('sdg:unauthorized', listener);
    fetchMock.mockResolvedValueOnce(jsonResponse({ detail: 'Not logged in' }, 401));
    await expect(api.getAuthMe()).rejects.toThrow('Not logged in');
    expect(listener).not.toHaveBeenCalled();
    window.removeEventListener('sdg:unauthorized', listener);
  });
});
