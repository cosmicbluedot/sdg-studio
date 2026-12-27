import { Badge, Button, Group, Loader, Paper, Progress, Stack, Text } from '@mantine/core';
import { CheckCircle2, RotateCcw, ShieldAlert, ShieldCheck, XCircle } from 'lucide-react';
import type { RunStatusResponse } from '../../types';
import { RunApprovalBanner } from '../runs/RunApprovalBanner';

export interface CopyMaskActiveRunStripProps {
  activeRun: RunStatusResponse;
  rollingBack: boolean;
  currentUserId?: string | null;
  currentUserEmail?: string | null;
  onRunUpdated?: (updated: RunStatusResponse) => void;
  onCancelRun?: () => void;
  onRequestRollback: () => void;
  onResetRun: () => void;
}

/**
 * Full-width inline run progress, attestation, and rollback banner hoisted above the
 * Copy & Mask tabs so active execution status is visible regardless of the active tab.
 */
export function CopyMaskActiveRunStrip({
  activeRun,
  rollingBack,
  currentUserId,
  currentUserEmail,
  onRunUpdated,
  onCancelRun,
  onRequestRollback,
  onResetRun,
}: CopyMaskActiveRunStripProps) {
  const runStatus = activeRun.status;
  const isRunActive =
    runStatus === 'RUNNING' || runStatus === 'PENDING' || runStatus === 'QUEUED' || runStatus === 'CANCELLING';
  const canCancel = Boolean(
    onCancelRun &&
      (runStatus === 'RUNNING' || runStatus === 'PENDING' || runStatus === 'QUEUED' || runStatus === 'APPROVAL_PENDING')
  );
  const canReset =
    runStatus === 'COMPLETED' ||
    runStatus === 'FAILED' ||
    runStatus === 'CANCELLED' ||
    runStatus === 'ROLLED_BACK' ||
    runStatus === 'REJECTED';

  return (
    <Paper
      component="section"
      aria-label="Active migration run status"
      withBorder
      px="md"
      py="sm"
      radius="md"
      style={{ background: 'var(--sdg-surface-subtle)' }}
    >
      <Stack gap="xs">
        <Group justify="space-between" wrap="wrap" gap="sm">
          <Group gap="xs" wrap="wrap" style={{ minWidth: 0 }}>
            <Text size="xs" fw={700}>
              Active Run
            </Text>
            {runStatus === 'COMPLETED' ? (
              <Badge size="xs" color="teal" variant="light" leftSection={<CheckCircle2 size={10} aria-hidden="true" />}>
                Completed
              </Badge>
            ) : runStatus === 'FAILED' ? (
              <Badge size="xs" color="red" variant="light" leftSection={<XCircle size={10} aria-hidden="true" />}>
                Failed
              </Badge>
            ) : runStatus === 'ROLLED_BACK' ? (
              <Badge size="xs" color="orange" variant="light" leftSection={<RotateCcw size={10} aria-hidden="true" />}>
                Rolled Back
              </Badge>
            ) : runStatus === 'CANCELLED' ? (
              <Badge size="xs" color="gray" variant="light" leftSection={<XCircle size={10} aria-hidden="true" />}>
                Cancelled
              </Badge>
            ) : runStatus === 'CANCELLING' ? (
              <Badge size="xs" color="orange" variant="light" leftSection={<Loader size={10} color="orange" />}>
                Cancelling…
              </Badge>
            ) : runStatus === 'APPROVAL_PENDING' ? (
              <Badge
                size="xs"
                color="orange"
                variant="light"
                leftSection={<ShieldAlert size={10} aria-hidden="true" />}
              >
                Approval Pending
              </Badge>
            ) : runStatus === 'REJECTED' ? (
              <Badge size="xs" color="red" variant="light" leftSection={<XCircle size={10} aria-hidden="true" />}>
                Rejected
              </Badge>
            ) : runStatus === 'PENDING' || runStatus === 'QUEUED' ? (
              <Badge size="xs" color="indigo" variant="light">
                Queued
              </Badge>
            ) : (
              <Badge size="xs" color="indigo" variant="light" leftSection={<Loader size={10} />}>
                Migrating...
              </Badge>
            )}

            <Text
              size="xs"
              c={isRunActive ? (runStatus === 'CANCELLING' ? 'orange' : 'indigo') : 'dimmed'}
              fw={isRunActive ? 600 : 400}
            >
              {runStatus === 'CANCELLING'
                ? 'Cancelling migration...'
                : runStatus === 'APPROVAL_PENDING'
                  ? 'Awaiting four-eyes approval...'
                  : runStatus === 'REJECTED'
                    ? 'Rejected by approver'
                    : runStatus === 'PENDING' || runStatus === 'QUEUED'
                      ? 'Queued for execution...'
                      : isRunActive
                        ? activeRun.currentTable
                          ? `Copying & masking ${activeRun.currentTable}...`
                          : 'Initializing migration...'
                        : `${activeRun.rowsEmitted.toLocaleString()} rows copied`}
            </Text>

            {isRunActive && (
              <Text size="xs" c="dimmed" className="sdg-num">
                · {activeRun.rowsEmitted.toLocaleString()} rows copied
              </Text>
            )}
          </Group>

          <Group gap={6} wrap="wrap" style={{ flexShrink: 0 }}>
            {canCancel && onCancelRun && (
              <Button size="compact-xs" color="red" variant="default" onClick={onCancelRun}>
                Cancel
              </Button>
            )}
            {(runStatus === 'COMPLETED' || Boolean(activeRun.copyMaskAudit)) && (
              <Button
                component="a"
                href={`/api/v1/runs/${encodeURIComponent(activeRun.runId)}/attestation?format=html`}
                target="_blank"
                rel="noopener noreferrer"
                size="compact-xs"
                variant="default"
                leftSection={<ShieldCheck size={12} aria-hidden="true" />}
              >
                Attestation
              </Button>
            )}
            {activeRun.hasManifest && (
              <Button
                size="compact-xs"
                color="orange"
                variant="light"
                leftSection={<RotateCcw size={12} aria-hidden="true" />}
                loading={rollingBack}
                disabled={runStatus === 'ROLLED_BACK'}
                onClick={onRequestRollback}
              >
                {runStatus === 'ROLLED_BACK' ? 'Rolled Back' : 'Rollback Target DB'}
              </Button>
            )}
            {canReset && (
              <Button size="compact-xs" variant="subtle" color="gray" onClick={onResetRun}>
                Dismiss
              </Button>
            )}
          </Group>
        </Group>

        <RunApprovalBanner
          run={activeRun}
          currentUserId={currentUserId}
          currentUserEmail={currentUserEmail}
          onRunUpdated={onRunUpdated}
        />

        {isRunActive && (
          <Progress
            value={100}
            animated
            striped
            size="xs"
            color={runStatus === 'CANCELLING' ? 'orange' : 'indigo'}
            aria-label="Migration run in progress"
          />
        )}
      </Stack>
    </Paper>
  );
}
