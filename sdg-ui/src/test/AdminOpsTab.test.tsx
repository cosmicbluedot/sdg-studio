import { MantineProvider } from '@mantine/core';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api';
import { AdminPortalView } from '../components/AdminPortalView';
import { AdminOpsTab } from '../components/admin/AdminOpsTab';
import type { AdminSummaryResponse, ConcurrencyQuotaStatus, KmsStatus, RetentionStatus } from '../types';

const KMS_STATUS: KmsStatus = {
  provider: 'vault-transit',
  activeKeyId: 'vault:transit/sdg-signing:v3',
  signingAlgorithm: 'EdDSA',
  keyringEnabled: true,
  activeSecretKid: 'kid-2026-06',
  totalKeys: 3,
  retiredVerifyKeys: 2,
  dynamicCredentialsEnabled: true,
  vaultAddr: 'https://vault.internal:8200',
};

const RETENTION_STATUS: RetentionStatus = {
  enabled: true,
  maxAgeDays: 30,
  maxRunsPerProject: 100,
  maxArtifactBytesPerProject: 0,
  dryRun: false,
  cron: '0 0 3 * * *',
};

const QUOTA_STATUS: ConcurrencyQuotaStatus = {
  maxActiveRunsPerProject: 4,
  clusterActiveRuns: 3,
  maxClusterActiveRuns: 16,
  projects: [{ project: 'payments', activeRuns: 2, limit: 4 }],
};

describe('AdminOpsTab & lazy AdminPortalView integration', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('renders KMS status, quota gauges, audit verification + exports, retention GC dry-run/live, and support bundle link', async () => {
    vi.spyOn(api, 'getKmsStatus').mockResolvedValue(KMS_STATUS);
    vi.spyOn(api, 'getRetentionStatus').mockResolvedValue(RETENTION_STATUS);
    vi.spyOn(api, 'getAdminOpsQuotas').mockResolvedValue(QUOTA_STATUS);
    const verifySpy = vi.spyOn(api, 'verifyAuditChain').mockResolvedValue({
      valid: true,
      entriesChecked: 42,
      checkpointsVerified: 1,
      latestSeqNo: 42,
      latestEntryHash: 'abc123def456',
    });
    const gcSpy = vi
      .spyOn(api, 'runRetentionGc')
      .mockResolvedValueOnce({
        dryRun: true,
        runsEvaluated: 10,
        runsPruned: 2,
        filesDeleted: 6,
        bytesReclaimed: 4096,
      })
      .mockResolvedValueOnce({
        dryRun: false,
        runsEvaluated: 10,
        runsPruned: 2,
        filesDeleted: 6,
        bytesReclaimed: 4096,
      });

    render(
      <MantineProvider env="test">
        <AdminOpsTab active refreshKey={0} />
      </MantineProvider>
    );

    expect(await screen.findByText('vault-transit')).toBeVisible();
    expect(screen.getByText('vault:transit/sdg-signing:v3')).toBeVisible();
    expect(screen.getByText('kid-2026-06')).toBeVisible();
    expect(screen.getByText('Cluster 3 / 16')).toBeVisible();
    expect(screen.getByText('payments')).toBeVisible();

    const bundleLink = screen.getByRole('link', { name: /Download Support Bundle/i });
    expect(bundleLink).toHaveAttribute('href', '/api/admin/support-bundle');
    expect(screen.getByRole('link', { name: /Export OCSF/i })).toHaveAttribute(
      'href',
      '/api/admin/audit/export?format=ocsf'
    );
    expect(screen.getByRole('link', { name: /Export CEF/i })).toHaveAttribute(
      'href',
      '/api/admin/audit/export?format=cef'
    );

    fireEvent.click(screen.getByRole('button', { name: 'Verify Audit Chain' }));
    await waitFor(() => expect(verifySpy).toHaveBeenCalledTimes(1));
    expect(await screen.findByText('Hash-Chain Verified')).toBeVisible();
    expect(screen.getByText(/Head hash: abc123def456/i)).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: 'Dry-Run GC' }));
    await waitFor(() => expect(gcSpy).toHaveBeenNthCalledWith(1, true));
    expect(await screen.findByText(/Would prune 2 run\(s\)/i)).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: 'Run Retention GC' }));
    await waitFor(() => expect(gcSpy).toHaveBeenNthCalledWith(2, false));
    expect(await screen.findByText(/Pruned 2 run\(s\)/i)).toBeVisible();
  });

  it('surfaces error banner on load failure and lazy-loads from AdminPortalView', async () => {
    vi.spyOn(api, 'getKmsStatus').mockRejectedValueOnce(new Error('KMS unreachable'));
    vi.spyOn(api, 'getRetentionStatus').mockResolvedValue(RETENTION_STATUS);
    vi.spyOn(api, 'getAdminOpsQuotas').mockResolvedValue(QUOTA_STATUS);

    const { unmount } = render(
      <MantineProvider env="test">
        <AdminOpsTab active refreshKey={0} />
      </MantineProvider>
    );

    expect(await screen.findByText(/KMS unreachable/)).toBeVisible();
    unmount();

    const summary: AdminSummaryResponse = {
      isAppAdmin: true,
      storageMode: 'database',
      storageEngine: 'PostgreSQL 17',
      migrationMode: 'auto',
      projectCount: 1,
      accessibleProjectCount: 1,
      teamCount: 0,
      userCount: 1,
      auditCount: 0,
      activeTokenCount: 0,
      roleCapabilities: [],
    };
    vi.spyOn(api, 'getAdminSummary').mockResolvedValue(summary);
    vi.spyOn(api, 'listUsers').mockResolvedValue([]);
    vi.spyOn(api, 'listTeams').mockResolvedValue([]);
    vi.spyOn(api, 'listAdminProjectsPage').mockResolvedValue({
      items: [],
      page: 0,
      size: 10,
      totalElements: 0,
      totalPages: 0,
    });
    vi.spyOn(api, 'getKmsStatus').mockResolvedValue(KMS_STATUS);

    const user = userEvent.setup();
    render(
      <MantineProvider env="test">
        <AdminPortalView
          currentUserId="usr-admin"
          onBackToWorkspace={vi.fn()}
          onOpenProject={vi.fn().mockResolvedValue(undefined)}
          onWorkspacesChanged={vi.fn().mockResolvedValue(undefined)}
        />
      </MantineProvider>
    );

    const opsTab = await screen.findByRole('tab', { name: /Day-2 Ops & KMS/i });
    await user.click(opsTab);
    expect(await screen.findByText('Day-2 Platform Operations, KMS & Governance')).toBeVisible();
  });
});
