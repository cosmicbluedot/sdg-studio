import { MantineProvider } from '@mantine/core';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api';
import { AuthzProvider } from '../auth/AuthzContext';
import { isSelfApprovalBlocked, RunApprovalBanner } from '../components/runs/RunApprovalBanner';
import { RunDetailInspectorCard } from '../components/runs/RunDetailInspectorCard';
import { RunStatusBadge } from '../components/runs/RunHistoryList';
import type { ProjectRole, RunStatusResponse } from '../types';

const ADMIN_ROLE: ProjectRole = 'PROJECT_ADMIN';

const PENDING_RUN: RunStatusResponse = {
  runId: 'run-pending-1',
  workspace: 'payments',
  triggeredBy: 'alice@sdg.local',
  requestedByUserId: 'usr-alice',
  approvalRequired: true,
  approvalReason: 'Production PII copy requires four-eyes signoff',
  status: 'APPROVAL_PENDING',
  startedAt: '2026-06-01T10:00:00Z',
  finishedAt: null,
  formats: ['SQL'],
  currentTable: null,
  rowsEmitted: 0,
  hasManifest: false,
  exportedFiles: [],
  qualityReport: null,
  error: null,
};

describe('RunApprovalBanner & four-eyes approval UI', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('detects self-approval across userId and email/triggeredBy', () => {
    expect(isSelfApprovalBlocked(PENDING_RUN, 'USR-ALICE', 'other@sdg.local')).toBe(true);
    expect(isSelfApprovalBlocked(PENDING_RUN, 'usr-bob', 'Alice@sdg.local')).toBe(true);
    expect(isSelfApprovalBlocked({ requestedByUserId: null, triggeredBy: 'usr-alice' }, 'usr-alice', null)).toBe(true);
    expect(isSelfApprovalBlocked(PENDING_RUN, 'usr-bob', 'bob@sdg.local')).toBe(false);
  });

  it('disables Approve with four-eyes tooltip when requester views own pending run', async () => {
    const user = userEvent.setup();
    render(
      <MantineProvider env="test">
        <AuthzProvider
          projectPermissions={['PROJECT_READ', 'JOB_APPROVE']}
          globalPermissions={[]}
          role={ADMIN_ROLE}
          openMode={false}
        >
          <RunApprovalBanner run={PENDING_RUN} currentUserId="usr-alice" currentUserEmail="alice@sdg.local" />
        </AuthzProvider>
      </MantineProvider>
    );

    expect(screen.getByText('Four-Eyes Approval Pending')).toBeVisible();
    expect(screen.getByText(/Production PII copy requires four-eyes signoff/)).toBeVisible();
    expect(screen.getByText(/Four-eyes policy forbids self-approval/i)).toBeVisible();

    const approveBtn = screen.getByRole('button', { name: 'Approve' });
    expect(approveBtn).toBeDisabled();
    expect(approveBtn.closest('span')).toHaveAttribute('title', 'Four-eyes policy forbids self-approval');

    await user.hover(approveBtn.closest('span')!);
    expect(await screen.findByText('Four-eyes policy forbids self-approval')).toBeVisible();

    expect(screen.getByRole('button', { name: 'Reject' })).toBeEnabled();
  });

  it('allows distinct admin to approve and reject pending runs via RunDetailInspectorCard', async () => {
    const onRunUpdated = vi.fn();
    const approveSpy = vi.spyOn(api, 'approveRun').mockResolvedValue({
      ...PENDING_RUN,
      status: 'PENDING',
      approvedBy: 'bob@sdg.local',
    });
    const rejectSpy = vi.spyOn(api, 'rejectRun').mockResolvedValue({
      ...PENDING_RUN,
      status: 'REJECTED',
      approvedBy: 'bob@sdg.local',
      rejectionReason: 'Outside change window',
    });

    const { rerender } = render(
      <MantineProvider env="test">
        <AuthzProvider
          projectPermissions={['PROJECT_READ', 'JOB_APPROVE']}
          globalPermissions={[]}
          role={ADMIN_ROLE}
          openMode={false}
        >
          <RunDetailInspectorCard
            selectedRun={PENDING_RUN}
            runNumber={1}
            canRun
            currentUserId="usr-bob"
            currentUserEmail="bob@sdg.local"
            previewLoadingPath={null}
            rollingBack={false}
            onCancelRun={vi.fn()}
            onRunUpdated={onRunUpdated}
            onInspectArtifact={vi.fn()}
            onRollback={vi.fn()}
          />
        </AuthzProvider>
      </MantineProvider>
    );

    expect(screen.getByText('Approval Pending')).toBeVisible();
    const commentInput = screen.getByLabelText('Approval comment or rejection reason');
    fireEvent.change(commentInput, { target: { value: 'Verified ticket CHG-42' } });
    fireEvent.click(screen.getByRole('button', { name: 'Approve' }));

    await waitFor(() => expect(approveSpy).toHaveBeenCalledWith('run-pending-1', 'Verified ticket CHG-42'));
    expect(onRunUpdated).toHaveBeenCalledTimes(1);

    fireEvent.change(commentInput, { target: { value: 'Outside change window' } });
    fireEvent.click(screen.getByRole('button', { name: 'Reject' }));

    await waitFor(() => expect(rejectSpy).toHaveBeenCalledWith('run-pending-1', 'Outside change window'));
    expect(onRunUpdated).toHaveBeenCalledTimes(2);

    rerender(
      <MantineProvider env="test">
        <RunDetailInspectorCard
          selectedRun={{
            ...PENDING_RUN,
            status: 'REJECTED',
            approvedBy: 'bob@sdg.local',
            rejectionReason: 'Outside change window',
          }}
          runNumber={1}
          canRun
          previewLoadingPath={null}
          rollingBack={false}
          onCancelRun={vi.fn()}
          onInspectArtifact={vi.fn()}
          onRollback={vi.fn()}
        />
      </MantineProvider>
    );

    expect(screen.getByText('Run Rejected')).toBeVisible();
    expect(screen.getByText('Outside change window')).toBeVisible();
    expect(screen.getByText('Rejected')).toBeVisible();
  });

  it('renders RunStatusBadge states and non-approver message cleanly', () => {
    render(
      <MantineProvider env="test">
        <RunStatusBadge status="APPROVAL_PENDING" />
        <RunStatusBadge status="REJECTED" />
        <RunApprovalBanner run={PENDING_RUN} canApprove={false} />
      </MantineProvider>
    );

    expect(screen.getByText('Approval Pending')).toBeVisible();
    expect(screen.getByText('Rejected')).toBeVisible();
    expect(screen.getByText(/Waiting for a distinct PROJECT_ADMIN or APP_ADMIN/i)).toBeVisible();
  });
});
