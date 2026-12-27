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
    expect(OPENAPI_API_VERSION).toBe('0.11.0');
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

  it('forwards execution parity options on api.startGeneration and evaluates PII policy report', async () => {
    const startReqSample: OpenApiSchema<'StartRunRequest'> = {
      formats: ['PARQUET', 'JDBC'],
      workers: 4,
      parquetCompression: 'ZSTD',
      parquetLogicalTypes: true,
      noManifest: true,
    };
    expect(startReqSample.parquetCompression).toBe('ZSTD');

    const policyReportPayload: OpenApiSchema<'PiiPolicyReport'> = {
      totalTablesEvaluated: 2,
      detectedPiiColumns: 2,
      maskedColumns: 1,
      exemptedColumns: 0,
      unmaskedBlockers: 1,
      fkDriftWarnings: 0,
      passed: false,
      passedStrict: false,
      findings: [
        {
          table: 'customers',
          column: 'ssn',
          piiCategory: 'GOVERNMENT_ID',
          detectedStrategy: 'SSN',
          configuredStrategy: null,
          exempted: false,
          exemptionReason: null,
          fkCoherenceDrift: false,
          fkCoherenceDetail: null,
          status: 'UNMASKED_BLOCKER',
        },
      ],
    };

    const fetchMock = vi
      .fn()
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            runId: 'run-parity-1',
            workspace: 'demo',
            status: 'PENDING',
            startedAt: '2026-01-01T00:00:00Z',
            finishedAt: null,
            formats: ['PARQUET'],
            currentTable: null,
            rowsEmitted: 0,
            hasManifest: false,
            exportedFiles: [],
            qualityReport: null,
            error: null,
          }),
          { status: 202, headers: { 'Content-Type': 'application/json' } }
        )
      )
      .mockResolvedValueOnce(
        new Response(JSON.stringify(policyReportPayload), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        })
      );
    vi.stubGlobal('fetch', fetchMock);
    try {
      const run = await api.startGeneration('demo', {
        formats: ['PARQUET'],
        workers: 2,
        parquetCompression: 'SNAPPY',
        parquetLogicalTypes: true,
        noManifest: true,
      });
      expect(run.runId).toBe('run-parity-1');
      const [genUrl, genInit] = fetchMock.mock.calls[0];
      expect(genUrl).toBe('/api/v1/projects/demo/runs');
      expect(JSON.parse(String(genInit?.body))).toMatchObject({
        formats: ['PARQUET'],
        workers: 2,
        parquetCompression: 'SNAPPY',
        parquetLogicalTypes: true,
        noManifest: true,
      });

      const report = await api.evaluateCopyMaskPolicyReport('demo', {
        includedTables: ['customers'],
        masksByTable: { customers: { email: 'EMAIL' } },
        exemptions: {},
      });
      expect(report.passed).toBe(false);
      expect(report.unmaskedBlockers).toBe(1);
      expect(report.findings[0].status).toBe('UNMASKED_BLOCKER');
      const [repUrl, repInit] = fetchMock.mock.calls[1];
      expect(repUrl).toBe('/api/v1/projects/demo/copy-mask/policy-report');
      expect(repInit?.method).toBe('POST');
    } finally {
      vi.unstubAllGlobals();
    }
  });

  it('lists and applies domain packs via packsApi and forwards chaosConfig on startGeneration', async () => {
    const fetchMock = vi
      .fn()
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            packs: [
              {
                id: 'BANKING_LEDGER',
                slug: 'banking-ledger',
                name: 'Banking Ledger',
                domain: 'Finance',
                description: 'Double-entry ledger pack',
                highlights: ['RunningBalance'],
                tables: ['ledger_entries'],
                holidayPresets: ['NYSE'],
                ruleCount: 4,
              },
            ],
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } }
        )
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            packId: 'BANKING_LEDGER',
            packName: 'Banking Ledger',
            tablesUpdated: 1,
            rulesAdded: 4,
            rulesOverwritten: 0,
            appliedSummaries: ['Added stateAccumulators on ledger_entries'],
            saved: true,
            version: 2,
            config: {
              name: 'demo',
              dialect: 'POSTGRESQL',
              seed: 42,
              defaultRows: 100,
              edgeCaseRate: 0,
              chunkCommitSize: 1000,
              ddlFiles: [],
              tables: {},
            },
            issues: [],
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } }
        )
      )
      .mockResolvedValueOnce(
        new Response(
          JSON.stringify({
            runId: 'run-chaos-1',
            workspace: 'demo',
            status: 'PENDING',
            startedAt: '2026-01-01T00:00:00Z',
            finishedAt: null,
            formats: ['CSV'],
            currentTable: null,
            rowsEmitted: 0,
            hasManifest: false,
            exportedFiles: [],
            qualityReport: null,
            error: null,
          }),
          { status: 202, headers: { 'Content-Type': 'application/json' } }
        )
      );

    vi.stubGlobal('fetch', fetchMock);
    try {
      const catalog = await api.listPacks();
      expect(fetchMock).toHaveBeenNthCalledWith(1, '/api/v1/packs', undefined);
      expect(catalog.packs[0].id).toBe('BANKING_LEDGER');

      const applied = await api.applyPack('demo', { packId: 'BANKING_LEDGER', save: true });
      expect(applied.rulesAdded).toBe(4);
      expect(fetchMock.mock.calls[1][0]).toBe('/api/v1/projects/demo/packs/apply');

      await api.startGeneration('demo', {
        formats: ['CSV'],
        chaosConfig: { enabled: true, rate: 0.05, modes: ['BAD_DATE_FORMAT'] },
      });
      expect(JSON.parse(String(fetchMock.mock.calls[2][1]?.body))).toMatchObject({
        formats: ['CSV'],
        chaosConfig: { enabled: true, rate: 0.05, modes: ['BAD_DATE_FORMAT'] },
      });
    } finally {
      vi.unstubAllGlobals();
    }
  });
});
