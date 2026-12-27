import { Alert, Button, Group, Stack, Text, TextInput, Tooltip } from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { Check, ShieldAlert, X } from 'lucide-react';
import { useState } from 'react';
import { api } from '../../api';
import { useAuthz } from '../../auth/AuthzContext';
import type { RunStatusResponse } from '../../types';

export interface RunApprovalBannerProps {
  run: RunStatusResponse;
  currentUserId?: string | null;
  currentUserEmail?: string | null;
  canApprove?: boolean;
  onRunUpdated?: (updated: RunStatusResponse) => void;
}

export function isSelfApprovalBlocked(
  run: Pick<RunStatusResponse, 'requestedByUserId' | 'triggeredBy'>,
  currentUserId?: string | null,
  currentUserEmail?: string | null
): boolean {
  const uid = currentUserId?.trim().toLowerCase();
  const email = currentUserEmail?.trim().toLowerCase();
  const reqUid = run.requestedByUserId?.trim().toLowerCase();
  const trig = run.triggeredBy?.trim().toLowerCase();
  if (uid && reqUid && uid === reqUid) return true;
  if (email && trig && email === trig) return true;
  if (uid && trig && uid === trig) return true;
  if (email && reqUid && email === reqUid) return true;
  return false;
}

export function RunApprovalBanner({
  run,
  currentUserId,
  currentUserEmail,
  canApprove,
  onRunUpdated,
}: RunApprovalBannerProps) {
  const authz = useAuthz();
  const [note, setNote] = useState('');
  const [submitting, setSubmitting] = useState<'approve' | 'reject' | null>(null);

  if (run.status === 'REJECTED') {
    return (
      <Alert color="red" variant="light" icon={<X size={16} aria-hidden="true" />} title="Run Rejected">
        <Stack gap={4}>
          <Text size="xs">
            {run.rejectionReason?.trim() || 'This run was rejected during four-eyes approval review.'}
          </Text>
          {(run.requestedByUserId || run.triggeredBy || run.approvedBy) && (
            <Text size="xs" c="dimmed">
              {run.requestedByUserId || run.triggeredBy
                ? `Requested by ${run.triggeredBy ?? run.requestedByUserId}`
                : ''}
              {run.approvedBy ? ` · Reviewed by ${run.approvedBy}` : ''}
            </Text>
          )}
        </Stack>
      </Alert>
    );
  }

  if (run.status !== 'APPROVAL_PENDING') {
    return null;
  }

  const effectiveCanApprove =
    canApprove !== undefined
      ? canApprove
      : authz.openMode || authz.can('JOB_APPROVE') || authz.can('MEMBERSHIP_MANAGE');
  const selfApproval = isSelfApprovalBlocked(run, currentUserId, currentUserEmail);
  const requesterLabel =
    run.triggeredBy && run.requestedByUserId && run.triggeredBy !== run.requestedByUserId
      ? `${run.triggeredBy} (${run.requestedByUserId})`
      : (run.triggeredBy ?? run.requestedByUserId ?? 'unknown');

  async function handleApprove() {
    setSubmitting('approve');
    try {
      const updated = await api.approveRun(run.runId, note);
      setNote('');
      onRunUpdated?.(updated);
      notifications.show({
        title: 'Run Approved',
        message: `Approved ${run.runId} for execution.`,
        color: 'teal',
      });
    } catch (e) {
      notifications.show({ title: 'Approval failed', message: String(e), color: 'red' });
    } finally {
      setSubmitting(null);
    }
  }

  async function handleReject() {
    setSubmitting('reject');
    try {
      const updated = await api.rejectRun(run.runId, note);
      setNote('');
      onRunUpdated?.(updated);
      notifications.show({
        title: 'Run Rejected',
        message: `Rejected ${run.runId}.`,
        color: 'orange',
      });
    } catch (e) {
      notifications.show({ title: 'Rejection failed', message: String(e), color: 'red' });
    } finally {
      setSubmitting(null);
    }
  }

  return (
    <Alert
      color="orange"
      variant="light"
      icon={<ShieldAlert size={16} aria-hidden="true" />}
      title="Four-Eyes Approval Pending"
    >
      <Stack gap="xs">
        <Text size="xs">
          <strong>Requester:</strong> {requesterLabel}
          {run.approvalReason ? ` · ${run.approvalReason}` : ''}
        </Text>

        {selfApproval && (
          <Text size="xs" c="orange" fw={600}>
            Four-eyes policy forbids self-approval. Another PROJECT_ADMIN or APP_ADMIN must approve this run.
          </Text>
        )}

        {effectiveCanApprove ? (
          <Group gap="xs" align="flex-end" wrap="wrap">
            <TextInput
              size="xs"
              style={{ flex: 1, minWidth: 200 }}
              aria-label="Approval comment or rejection reason"
              placeholder="Optional comment or rejection reason..."
              value={note}
              onChange={(e) => setNote(e.currentTarget.value)}
              disabled={submitting !== null}
            />
            <Tooltip label="Four-eyes policy forbids self-approval" disabled={!selfApproval} withArrow>
              <span title={selfApproval ? 'Four-eyes policy forbids self-approval' : undefined}>
                <Button
                  size="xs"
                  color="teal"
                  leftSection={<Check size={13} aria-hidden="true" />}
                  disabled={selfApproval || submitting !== null}
                  loading={submitting === 'approve'}
                  onClick={() => void handleApprove()}
                >
                  Approve
                </Button>
              </span>
            </Tooltip>
            <Button
              size="xs"
              color="red"
              variant="light"
              leftSection={<X size={13} aria-hidden="true" />}
              disabled={submitting !== null}
              loading={submitting === 'reject'}
              onClick={() => void handleReject()}
            >
              Reject
            </Button>
          </Group>
        ) : (
          <Text size="xs" c="dimmed">
            Waiting for a distinct PROJECT_ADMIN or APP_ADMIN with approval permission.
          </Text>
        )}
      </Stack>
    </Alert>
  );
}
