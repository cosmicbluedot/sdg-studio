import { Badge, Button, Code, CopyButton, Group, Paper, Popover, ScrollArea, Stack, Text } from '@mantine/core';
import {
  AlertTriangle,
  Check,
  CheckCircle2,
  Clock,
  Copy,
  Eye,
  Play,
  ShieldAlert,
  ShieldCheck,
  Terminal,
} from 'lucide-react';
import type { PiiPolicyReport } from '../../api/runsApi';
import type { CopyMaskDryRunPreview, RunStatusResponse } from '../../types';

export interface CopyMaskPreFlightBarProps {
  sourceUrl: string;
  targetUrl: string;
  targetLoadMode: 'APPEND' | 'CLEAN_AND_LOAD';
  needsTargetJdbc: boolean;
  hasDangerOverride?: boolean;
  scopedTableCount: number;
  maskedColumnCount: number;
  policyReport: PiiPolicyReport | null;
  previewData: CopyMaskDryRunPreview | null;
  previewLoading: boolean;
  isDirty: boolean;
  canEditPolicy: boolean;
  canRun: boolean;
  launching: boolean;
  activeRun: RunStatusResponse | null;
  recentRuns?: RunStatusResponse[];
  cliSnippet: string;
  onJumpToTab: (tab: 'scope' | 'policy') => void;
  onFocusBlockers?: () => void;
  onConfigureConnection?: (kind: 'source' | 'target') => void;
  onSelectRecentRun?: (run: RunStatusResponse) => void;
  onOpenDryRun: () => void;
  onRequestStartMigration: () => void;
}

export function CopyMaskPreFlightBar({
  sourceUrl,
  targetUrl,
  targetLoadMode,
  needsTargetJdbc,
  hasDangerOverride = false,
  scopedTableCount,
  maskedColumnCount,
  policyReport,
  previewData,
  previewLoading,
  isDirty,
  canEditPolicy,
  canRun,
  launching,
  activeRun,
  recentRuns = [],
  cliSnippet,
  onJumpToTab,
  onFocusBlockers,
  onConfigureConnection,
  onSelectRecentRun,
  onOpenDryRun,
  onRequestStartMigration,
}: CopyMaskPreFlightBarProps) {
  const missingSource = !sourceUrl.trim();
  const missingTarget = needsTargetJdbc && !targetUrl.trim();
  const unmaskedBlockers = policyReport?.unmaskedBlockers ?? 0;
  const policyBlocked = unmaskedBlockers > 0;
  const blocked = missingSource || missingTarget || policyBlocked;
  const isSaveAndRun = Boolean(isDirty && canEditPolicy);
  const runStatus = activeRun?.status;
  const isRunActive =
    runStatus === 'RUNNING' || runStatus === 'PENDING' || runStatus === 'QUEUED' || runStatus === 'CANCELLING';
  const dangerButton = hasDangerOverride || (targetLoadMode === 'CLEAN_AND_LOAD' && needsTargetJdbc);

  return (
    <Paper
      component="section"
      aria-label="Migration pre-flight and launch"
      withBorder
      px="md"
      py="sm"
      radius="md"
      style={{ background: 'var(--sdg-surface-bg)' }}
    >
      <Stack gap="xs">
        <Group justify="space-between" align="center" wrap="wrap" gap="sm">
          {/* Left: 1-Click Readiness Fixer Pills */}
          <Group gap={6} wrap="wrap" style={{ flex: '1 1 360px', minWidth: 0 }}>
            <Button
              size="compact-xs"
              variant="light"
              color={missingSource ? 'orange' : 'teal'}
              style={{ minHeight: 28 }}
              leftSection={
                missingSource ? (
                  <AlertTriangle size={12} aria-hidden="true" />
                ) : (
                  <CheckCircle2 size={12} aria-hidden="true" />
                )
              }
              onClick={() => {
                onJumpToTab('scope');
                onConfigureConnection?.('source');
              }}
            >
              {missingSource ? 'Source: Missing URL' : 'Source: Ready'}
            </Button>

            <Button
              size="compact-xs"
              variant="light"
              color={missingTarget ? 'orange' : targetLoadMode === 'CLEAN_AND_LOAD' && needsTargetJdbc ? 'red' : 'teal'}
              style={{ minHeight: 28 }}
              leftSection={
                missingTarget ? (
                  <AlertTriangle size={12} aria-hidden="true" />
                ) : (
                  <CheckCircle2 size={12} aria-hidden="true" />
                )
              }
              onClick={() => {
                onJumpToTab('scope');
                onConfigureConnection?.('target');
              }}
            >
              {missingTarget
                ? 'Target: Missing URL'
                : !needsTargetJdbc
                  ? 'Target: Files only'
                  : targetLoadMode === 'CLEAN_AND_LOAD'
                    ? 'Target: Clean & Load'
                    : 'Target: Append'}
            </Button>

            <Button
              size="compact-xs"
              variant="light"
              color={unmaskedBlockers > 0 ? 'red' : maskedColumnCount > 0 ? 'teal' : 'gray'}
              style={{ minHeight: 28 }}
              leftSection={
                unmaskedBlockers > 0 ? (
                  <ShieldAlert size={12} aria-hidden="true" />
                ) : (
                  <CheckCircle2 size={12} aria-hidden="true" />
                )
              }
              onClick={() => {
                onJumpToTab('policy');
                if (unmaskedBlockers > 0) onFocusBlockers?.();
              }}
            >
              {unmaskedBlockers > 0
                ? `${unmaskedBlockers} unmasked`
                : `${maskedColumnCount} col${maskedColumnCount === 1 ? '' : 's'} masked`}
            </Button>

            <Button
              size="compact-xs"
              variant="light"
              color={
                previewData?.zeroPiiLeakVerified === true
                  ? 'teal'
                  : previewData?.zeroPiiLeakVerified === false
                    ? 'orange'
                    : 'gray'
              }
              style={{ minHeight: 28 }}
              leftSection={<Eye size={12} aria-hidden="true" />}
              onClick={onOpenDryRun}
            >
              {previewData?.zeroPiiLeakVerified === true
                ? '0 Leaks'
                : previewData?.zeroPiiLeakVerified === false
                  ? 'Warnings'
                  : 'Not run'}
            </Button>

            <Badge size="xs" variant="outline" color="gray" className="sdg-num" style={{ flexShrink: 0 }}>
              {scopedTableCount} table{scopedTableCount === 1 ? '' : 's'}
            </Badge>
          </Group>

          {/* Right: Always-reachable Launch & Tooling Actions */}
          <Group gap="xs" wrap="wrap" style={{ flexShrink: 0 }}>
            {recentRuns.length > 0 && (
              <Popover position="bottom-end" shadow="md" width={360}>
                <Popover.Target>
                  <Button size="xs" variant="subtle" color="gray" leftSection={<Clock size={13} aria-hidden="true" />}>
                    Recent ({recentRuns.length})
                  </Button>
                </Popover.Target>
                <Popover.Dropdown p="xs">
                  <Stack gap={6}>
                    <Text size="xs" fw={700}>
                      Recent Copy &amp; Mask Runs
                    </Text>
                    <ScrollArea.Autosize mah={260}>
                      <Stack gap={6}>
                        {recentRuns.map((run) => (
                          <Paper key={run.runId} withBorder p="xs" radius="sm">
                            <Group justify="space-between" wrap="nowrap" gap="xs">
                              <div style={{ minWidth: 0 }}>
                                <Group gap={6} wrap="nowrap">
                                  <Badge
                                    size="xs"
                                    variant="light"
                                    color={
                                      run.status === 'COMPLETED'
                                        ? 'teal'
                                        : run.status === 'FAILED'
                                          ? 'red'
                                          : run.status === 'ROLLED_BACK'
                                            ? 'orange'
                                            : 'indigo'
                                    }
                                  >
                                    {run.status}
                                  </Badge>
                                  <Text size="11px" ff="monospace" truncate>
                                    {run.runId.slice(0, 12)}
                                  </Text>
                                </Group>
                                <Text size="11px" c="dimmed" className="sdg-num">
                                  {run.rowsEmitted.toLocaleString()} rows
                                </Text>
                              </div>
                              <Group gap={4} wrap="nowrap" style={{ flexShrink: 0 }}>
                                {onSelectRecentRun && (
                                  <Button size="compact-xs" variant="default" onClick={() => onSelectRecentRun(run)}>
                                    View Audit
                                  </Button>
                                )}
                                {(run.status === 'COMPLETED' || Boolean(run.copyMaskAudit)) && (
                                  <Button
                                    component="a"
                                    href={`/api/v1/runs/${encodeURIComponent(run.runId)}/attestation?format=html`}
                                    target="_blank"
                                    rel="noopener noreferrer"
                                    size="compact-xs"
                                    variant="subtle"
                                    aria-label={`Open attestation for ${run.runId}`}
                                  >
                                    <ShieldCheck size={12} aria-hidden="true" />
                                  </Button>
                                )}
                              </Group>
                            </Group>
                          </Paper>
                        ))}
                      </Stack>
                    </ScrollArea.Autosize>
                  </Stack>
                </Popover.Dropdown>
              </Popover>
            )}

            <Popover position="bottom-end" shadow="md" width={520} trapFocus>
              <Popover.Target>
                <Button size="xs" variant="default" leftSection={<Terminal size={13} aria-hidden="true" />}>
                  CLI
                </Button>
              </Popover.Target>
              <Popover.Dropdown p="sm">
                <Stack gap="xs">
                  <Group justify="space-between" align="center">
                    <Text size="xs" fw={700}>
                      CI / CLI Command
                    </Text>
                    <CopyButton value={cliSnippet}>
                      {({ copied, copy }) => (
                        <Button
                          size="compact-xs"
                          variant="light"
                          color={copied ? 'teal' : 'indigo'}
                          leftSection={copied ? <Check size={11} /> : <Copy size={11} />}
                          onClick={copy}
                        >
                          {copied ? 'Copied' : 'Copy'}
                        </Button>
                      )}
                    </CopyButton>
                  </Group>
                  <Code block fz="10.5px" style={{ overflowX: 'auto' }}>
                    {cliSnippet}
                  </Code>
                </Stack>
              </Popover.Dropdown>
            </Popover>

            <Button
              size="xs"
              variant="default"
              leftSection={<Eye size={13} aria-hidden="true" />}
              loading={previewLoading}
              disabled={missingSource}
              onClick={onOpenDryRun}
            >
              Dry-Run Preview
            </Button>

            <Button
              size="xs"
              color={dangerButton ? 'red' : 'indigo'}
              leftSection={
                runStatus === 'COMPLETED' ? (
                  <CheckCircle2 size={14} aria-hidden="true" />
                ) : (
                  <Play size={14} aria-hidden="true" />
                )
              }
              loading={launching || runStatus === 'RUNNING' || runStatus === 'CANCELLING'}
              disabled={!canRun || blocked || isRunActive}
              onClick={onRequestStartMigration}
            >
              {runStatus === 'COMPLETED'
                ? 'Run Migration Again'
                : !canRun
                  ? 'Read-Only (VIEWER)'
                  : isSaveAndRun
                    ? 'Save & Run Migration'
                    : 'Start Migration'}
            </Button>
          </Group>
        </Group>

        {policyBlocked && (
          <Text size="xs" c="red" fw={600} role="alert">
            Mask or exempt {unmaskedBlockers} detected PII column{unmaskedBlockers === 1 ? '' : 's'} to unlock launch.
          </Text>
        )}
      </Stack>
    </Paper>
  );
}
