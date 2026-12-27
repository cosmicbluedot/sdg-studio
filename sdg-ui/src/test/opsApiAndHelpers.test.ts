import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api';
import type { SubsetConfig } from '../types';
import {
  applyCopyMaskResumeOptions,
  buildResumeCliFlags,
  DEFAULT_COPY_MASK_RESUME_OPTIONS,
  normalizeExecutionMode,
} from '../components/copyMask/copyMaskPayloadHelper';

function okJson(body: unknown) {
  return new Response(JSON.stringify(body), {
    status: 200,
    headers: { 'content-type': 'application/json' },
  });
}

describe('opsApi and copyMaskPayloadHelper coverage', () => {
  const fetchMock = vi.fn<typeof fetch>();

  beforeEach(() => {
    vi.stubGlobal('fetch', fetchMock);
    fetchMock.mockReset();
    fetchMock.mockImplementation(async () => okJson({ ok: true }));
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  it('covers all opsApi endpoints and URL builders', async () => {
    await api.approveRun('run/1', ' Looks good ');
    await api.approveRun('run-2');
    await api.rejectRun('run/1', ' Missing ticket ');
    await api.rejectRun('run-2');
    await api.listPendingApprovals();
    await api.listPendingApprovals('shop prod');
    await api.getQuotaStatus('shop/1');
    await api.getQuotaStatus();
    await api.getAdminOpsQuotas();
    await api.getKmsStatus();
    await api.verifyAuditChain();
    await api.getRetentionStatus();
    await api.runRetentionGc(true);
    await api.runRetentionGc(false);
    await api.runRetentionGc();

    expect(api.exportAuditLogsUrl('ocsf')).toBe('/api/admin/audit/export?format=ocsf');
    expect(api.exportAuditLogsUrl('cef', '2026-01-01T00:00:00Z', 250)).toBe(
      '/api/admin/audit/export?format=cef&since=2026-01-01T00%3A00%3A00Z&limit=250'
    );
    expect(api.exportAuditLogsUrl('json', '   ', 0)).toBe('/api/admin/audit/export?format=json');
    expect(api.downloadSupportBundleUrl()).toBe('/api/admin/support-bundle');

    const calls = fetchMock.mock.calls.map(([u, init]) => ({
      url: String(u),
      method: init?.method ?? 'GET',
      body: init?.body ? JSON.parse(String(init.body)) : undefined,
    }));

    expect(calls).toContainEqual({
      url: '/api/v1/runs/run%2F1/approve',
      method: 'POST',
      body: { comment: 'Looks good' },
    });
    expect(calls).toContainEqual({
      url: '/api/v1/runs/run-2/approve',
      method: 'POST',
      body: {},
    });
    expect(calls).toContainEqual({
      url: '/api/v1/runs/run%2F1/reject',
      method: 'POST',
      body: { reason: 'Missing ticket' },
    });
    expect(calls).toContainEqual({
      url: '/api/v1/approvals/pending',
      method: 'GET',
      body: undefined,
    });
    expect(calls).toContainEqual({
      url: '/api/v1/approvals/pending?project=shop+prod',
      method: 'GET',
      body: undefined,
    });
    expect(calls).toContainEqual({
      url: '/api/v1/projects/shop%2F1/quotas',
      method: 'GET',
      body: undefined,
    });
    expect(calls).toContainEqual({
      url: '/api/admin/ops/quotas',
      method: 'GET',
      body: undefined,
    });
    expect(calls).toContainEqual({
      url: '/api/admin/kms/status',
      method: 'GET',
      body: undefined,
    });
    expect(calls).toContainEqual({
      url: '/api/admin/audit/verify',
      method: 'POST',
      body: undefined,
    });
    expect(calls).toContainEqual({
      url: '/api/admin/retention/status',
      method: 'GET',
      body: undefined,
    });
    expect(calls).toContainEqual({
      url: '/api/admin/retention/gc?dryRun=true',
      method: 'POST',
      body: undefined,
    });
    expect(calls).toContainEqual({
      url: '/api/admin/retention/gc?dryRun=false',
      method: 'POST',
      body: undefined,
    });
  });

  it('normalizes execution modes and forwards resume/incremental/approval fields via copyMaskPayloadHelper', async () => {
    expect(normalizeExecutionMode(undefined)).toBe('AUTO');
    expect(normalizeExecutionMode('TEMP_TABLE')).toBe('TEMP_TABLE');
    expect(normalizeExecutionMode('OUT_OF_CORE')).toBe('OUT_OF_CORE');

    const base = {
      sourceJdbcUrl: 'jdbc:postgresql://src:5432/app',
      sourceUsername: 'u',
      sourcePassword: 'p',
      formats: ['SQL' as const],
      subset: { enabled: true, anchorTable: 'ORDERS' } as SubsetConfig,
    };

    expect(applyCopyMaskResumeOptions(base, null)).toBe(base);

    const enriched = applyCopyMaskResumeOptions(base, {
      ...DEFAULT_COPY_MASK_RESUME_OPTIONS,
      executionMode: 'OUT_OF_CORE',
      resume: true,
      resumeRunId: ' mask-123 ',
      incrementalColumn: ' updated_at ',
      since: ' AUTO ',
      requireApproval: true,
      approvalReason: ' Prod copy ',
      queryTimeoutSeconds: 600,
    });

    expect(enriched.executionMode).toBe('OUT_OF_CORE');
    expect(enriched.subset?.executionMode).toBe('OUT_OF_CORE');
    expect(enriched.resume).toBe(true);
    expect(enriched.resumeRunId).toBe('mask-123');
    expect(enriched.incrementalColumn).toBe('updated_at');
    expect(enriched.since).toBe('AUTO');
    expect(enriched.requireApproval).toBe(true);
    expect(enriched.approvalReason).toBe('Prod copy');
    expect(enriched.queryTimeoutSeconds).toBe(600);

    await api.startCopyAndMask('shop', enriched);
    const copyMaskCall = fetchMock.mock.calls.find(([u]) => String(u) === '/api/v1/projects/shop/copy-mask');
    expect(copyMaskCall).toBeDefined();
    const sent = JSON.parse(String(copyMaskCall?.[1]?.body));
    expect(sent.executionMode).toBe('OUT_OF_CORE');
    expect(sent.resumeRunId).toBe('mask-123');
    expect(sent.incrementalColumn).toBe('updated_at');
    expect(sent.since).toBe('AUTO');
    expect(sent.requireApproval).toBe(true);

    expect(buildResumeCliFlags(null)).toEqual([]);
    expect(
      buildResumeCliFlags({
        executionMode: 'TEMP_TABLE',
        resume: true,
        resumeRunId: 'mask-9',
        incrementalColumn: 'updated_at',
        since: 'AUTO',
      })
    ).toEqual([
      '  --execution-mode TEMP_TABLE \\',
      '  --resume \\',
      '  --resume-run-id "mask-9" \\',
      '  --incremental-column "updated_at" \\',
      '  --since "AUTO" \\',
    ]);
  });
});
