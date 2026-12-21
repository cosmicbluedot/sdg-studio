import { describe, expect, it, vi } from 'vitest';
import { ApiConflictError, api, buildApiPath } from '../api';
import {
  OPENAPI_API_VERSION,
  OPENAPI_SCHEMA_COUNT,
  OPENAPI_SPEC_VERSION,
  type OpenApiSchema,
} from '../generated/openapi-types';

describe('OpenAPI 3.1 typed API client', () => {
  it('exposes generated OpenAPI version metadata and complete DTO schema count', () => {
    expect(OPENAPI_SPEC_VERSION).toBe('3.1.0');
    expect(OPENAPI_API_VERSION).toBe('0.2.3');
    expect(OPENAPI_SCHEMA_COUNT).toBeGreaterThanOrEqual(37);
    const sampleRun: OpenApiSchema<'RunStatus'> = {
      runId: 'run-1',
      workspace: 'demo',
      status: 'COMPLETED',
      startedAt: '2026-01-01T00:00:00Z',
      rowsEmitted: 100,
    };
    expect(sampleRun.status).toBe('COMPLETED');
  });

  it('interpolates encoded path parameters and skips blank query params', () => {
    const url = buildApiPath(
      '/api/v1/projects/{project}/scenarios/{slug}/checkout',
      { project: 'banking/demo', slug: 'vip card' },
      { cursor: 'abc', limit: 50, empty: '', omitted: undefined }
    );
    expect(url).toBe('/api/v1/projects/banking%2Fdemo/scenarios/vip%20card/checkout?cursor=abc&limit=50');
  });

  it('fetches enabled secret providers through typed v1 endpoint', async () => {
    const fetchMock = vi.fn().mockResolvedValue(
      new Response(
        JSON.stringify({
          envEnabled: true,
          allowedEnvPrefixes: ['SDG_SECRET_', 'SDG_DB_'],
          fileEnabled: true,
          filesBaseDir: '/var/run/sdg-secrets',
          vaultEnabled: false,
          awsSecretsEnabled: false,
          examples: ['env:SDG_DB_PASSWORD', 'file:db_password'],
        }),
        { status: 200, headers: { 'Content-Type': 'application/json' } }
      )
    );
    vi.stubGlobal('fetch', fetchMock);
    try {
      const res = await api.getSecretProviders();
      expect(fetchMock).toHaveBeenCalledWith('/api/v1/secrets/providers', undefined);
      expect(res.envEnabled).toBe(true);
      expect(res.allowedEnvPrefixes).toContain('SDG_DB_');
      expect(res.examples).toContain('env:SDG_DB_PASSWORD');
    } finally {
      vi.unstubAllGlobals();
    }
  });

  it('unwraps CursorPage data from /api/v1/projects/{project}/leases', async () => {
    const fetchMock = vi.fn().mockResolvedValue(
      new Response(
        JSON.stringify({
          data: [{ leaseId: 'lease-1', scenarioSlug: 'smoke', status: 'AVAILABLE' }],
          hasMore: false,
          nextCursor: null,
          total: 1,
        }),
        { status: 200, headers: { 'Content-Type': 'application/json' } }
      )
    );
    vi.stubGlobal('fetch', fetchMock);
    try {
      const leases = await api.listVendLeases('demo', 'smoke', 25);
      expect(fetchMock).toHaveBeenCalledWith('/api/v1/projects/demo/leases?limit=25&scenario=smoke', undefined);
      expect(leases).toHaveLength(1);
      expect(leases[0].leaseId).toBe('lease-1');
    } finally {
      vi.unstubAllGlobals();
    }
  });

  it('maps RFC 9457 409 responses into ApiConflictError', async () => {
    const fetchMock = vi.fn().mockResolvedValue(
      new Response(
        JSON.stringify({
          title: 'Conflict',
          status: 409,
          detail: 'Version mismatch',
          currentVersion: 7,
          expectedVersion: 6,
        }),
        { status: 409, headers: { 'Content-Type': 'application/problem+json' } }
      )
    );
    vi.stubGlobal('fetch', fetchMock);
    try {
      await expect(api.getConfig('demo')).rejects.toBeInstanceOf(ApiConflictError);
    } finally {
      vi.unstubAllGlobals();
    }
  });
});
