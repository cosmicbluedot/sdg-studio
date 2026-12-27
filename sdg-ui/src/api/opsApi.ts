import type {
  ApprovalPending,
  ApproveRunRequest,
  AuditVerificationResult,
  ConcurrencyQuotaStatus,
  KmsStatus,
  RejectRunRequest,
  RetentionGcReport,
  RetentionStatus,
  RunStatusResponse,
} from '../types';
import { request } from './http';

export type AuditExportFormat = 'ocsf' | 'cef' | 'json';

export const opsApi = {
  approveRun: (runId: string, comment?: string) => {
    const body: ApproveRunRequest = comment?.trim() ? { comment: comment.trim() } : {};
    return request<RunStatusResponse>(`/api/v1/runs/${encodeURIComponent(runId)}/approve`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
    });
  },

  rejectRun: (runId: string, reason?: string) => {
    const body: RejectRunRequest = reason?.trim() ? { reason: reason.trim() } : {};
    return request<RunStatusResponse>(`/api/v1/runs/${encodeURIComponent(runId)}/reject`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
    });
  },

  listPendingApprovals: (project?: string) => {
    const qs = new URLSearchParams();
    if (project?.trim()) qs.set('project', project.trim());
    const suffix = qs.toString();
    return request<ApprovalPending[]>(`/api/v1/approvals/pending${suffix ? `?${suffix}` : ''}`);
  },

  getQuotaStatus: (project?: string) => {
    if (project?.trim()) {
      return request<ConcurrencyQuotaStatus>(`/api/v1/projects/${encodeURIComponent(project.trim())}/quotas`);
    }
    return request<ConcurrencyQuotaStatus>('/api/admin/ops/quotas');
  },

  getAdminOpsQuotas: () => request<ConcurrencyQuotaStatus>('/api/admin/ops/quotas'),

  getKmsStatus: () => request<KmsStatus>('/api/admin/kms/status'),

  verifyAuditChain: () =>
    request<AuditVerificationResult>('/api/admin/audit/verify', {
      method: 'POST',
    }),

  exportAuditLogsUrl: (format: AuditExportFormat, since?: string, limit?: number): string => {
    const qs = new URLSearchParams({ format });
    if (since?.trim()) qs.set('since', since.trim());
    if (typeof limit === 'number' && Number.isFinite(limit) && limit > 0) {
      qs.set('limit', String(Math.floor(limit)));
    }
    return `/api/admin/audit/export?${qs.toString()}`;
  },

  getRetentionStatus: () => request<RetentionStatus>('/api/admin/retention/status'),

  runRetentionGc: (dryRun = false) =>
    request<RetentionGcReport>(`/api/admin/retention/gc?dryRun=${dryRun ? 'true' : 'false'}`, {
      method: 'POST',
    }),

  downloadSupportBundleUrl: (): string => '/api/admin/support-bundle',
};
