import {
  Badge,
  Button,
  Code,
  CopyButton,
  Divider,
  Group,
  Loader,
  Paper,
  Progress,
  Stack,
  Text,
  UnstyledButton,
} from '@mantine/core';
import {
  AlertTriangle,
  Check,
  CheckCircle2,
  Copy,
  Database,
  Eye,
  Play,
  RotateCcw,
  ShieldAlert,
  Terminal,
  XCircle,
} from 'lucide-react';
import type { PiiPolicyReport } from '../../api/runsApi';
import type { CopyMaskDryRunPreview, RunStatusResponse } from '../../types';
import { StudioDisclosureBand } from '../ui';

interface CopyMaskPreFlightRailProps {
  sourceUrl: string;
  targetUrl: string;
  targetLoadMode: 'APPEND' | 'CLEAN_AND_LOAD';
  needsTargetJdbc: boolean;
  scopedTableCount: number;
  maskedColumnCount: number;
  policyReport: PiiPolicyReport | null;
  previewData: CopyMaskDryRunPreview | null;
  previewLoading: boolean;
  isDirty: boolean;
  canEditPolicy: boolean;
  canRun: boolean;
  launching: boolean;
  rollingBack: boolean;
  activeRun: RunStatusResponse | null;
  cliSnippet: string;
  onJumpToTab: (tab: 'scope' | 'policy') => void;
  onConfigureConnection?: (kind: 'source' | 'target') => void;
  onOpenDryRun: () => void;
  onOpenProvisionModal: () => void;
  onRequestStartMigration: () => void;
  onRequestRollback: () => void;
  onResetRun: () => void;
}

export function CopyMaskPreFlightRail({
  sourceUrl,
  targetUrl,
  targetLoadMode,
  needsTargetJdbc,
  scopedTableCount,
  maskedColumnCount,
  policyReport,
  previewData,
  previewLoading,
  isDirty,
  canEditPolicy,
  canRun,
  launching,
  rollingBack,
  activeRun,
  cliSnippet,
  onJumpToTab,
  onConfigureConnection,
  onOpenDryRun,
  onOpenProvisionModal,
  onRequestStartMigration,
  onRequestRollback,
  onResetRun,
}: CopyMaskPreFlightRailProps) {
  const missingSource = !sourceUrl.trim();
  const missingTarget = needsTargetJdbc && !targetUrl.trim();
  const unmaskedBlockers = policyReport?.unmaskedBlockers ?? 0;
  const blocked = missingSource || missingTarget;
  const isSaveAndRun = Boolean(isDirty && canEditPolicy);

  return (
    <Paper
      component="aside"
      aria-label="Migration pre-flight and launch rail"
      withBorder
      p="md"
      radius="md"
      style={{
        position: 'sticky',
        top: 72,
        background: 'var(--sdg-surface-bg)',
      }}
    >
      <Stack gap="sm">
        <Group justify="space-between" align="center" wrap="nowrap">
          <Text size="xs" fw={700} tt="uppercase" c="dimmed" style={{ letterSpacing: '0.06em' }}>
            Pre-Flight &amp; Launch
          </Text>
          <Badge size="xs" variant="light" color="gray" className="sdg-num">
            {scopedTableCount} table{scopedTableCount === 1 ? '' : 's'}
          </Badge>
        </Group>

        {/* Live Readiness Checklist */}
        <Stack gap={4}>
          <UnstyledButton
            type="button"
            onClick={() => {
              onJumpToTab('scope');
              onConfigureConnection?.('source');
            }}
            style={{
              width: '100%',
              minHeight: 28,
              display: 'flex',
              alignItems: 'center',
              padding: '4px 6px',
              borderRadius: 6,
              textAlign: 'left',
            }}
          >
            <Group justify="space-between" wrap="nowrap" gap="xs" w="100%">
              <Group gap={6} wrap="nowrap">
                {missingSource ? (
                  <AlertTriangle size={13} color="var(--mantine-color-orange-6)" aria-hidden="true" />
                ) : (
                  <CheckCircle2 size={13} color="var(--mantine-color-teal-6)" aria-hidden="true" />
                )}
                <Text size="xs" fw={500}>
                  Source DB (Read-Only)
                </Text>
              </Group>
              <Badge size="xs" variant="light" color={missingSource ? 'orange' : 'teal'}>
                {missingSource ? 'Missing URL' : 'Ready'}
              </Badge>
            </Group>
          </UnstyledButton>

          <UnstyledButton
            type="button"
            onClick={() => {
              onJumpToTab('scope');
              onConfigureConnection?.('target');
            }}
            style={{
              width: '100%',
              minHeight: 28,
              display: 'flex',
              alignItems: 'center',
              padding: '4px 6px',
              borderRadius: 6,
              textAlign: 'left',
            }}
          >
            <Group justify="space-between" wrap="nowrap" gap="xs" w="100%">
              <Group gap={6} wrap="nowrap">
                {missingTarget ? (
                  <AlertTriangle size={13} color="var(--mantine-color-orange-6)" aria-hidden="true" />
                ) : (
                  <CheckCircle2 size={13} color="var(--mantine-color-teal-6)" aria-hidden="true" />
                )}
                <Text size="xs" fw={500}>
                  Target Destination
                </Text>
              </Group>
              <Badge
                size="xs"
                variant="light"
                color={
                  missingTarget ? 'orange' : targetLoadMode === 'CLEAN_AND_LOAD' && needsTargetJdbc ? 'red' : 'teal'
                }
              >
                {missingTarget
                  ? 'Missing URL'
                  : !needsTargetJdbc
                    ? 'Files only'
                    : targetLoadMode === 'CLEAN_AND_LOAD'
                      ? 'Clean & Load'
                      : 'Append'}
              </Badge>
            </Group>
          </UnstyledButton>

          <UnstyledButton
            type="button"
            onClick={() => onJumpToTab('policy')}
            style={{
              width: '100%',
              minHeight: 28,
              display: 'flex',
              alignItems: 'center',
              padding: '4px 6px',
              borderRadius: 6,
              textAlign: 'left',
            }}
          >
            <Group justify="space-between" wrap="nowrap" gap="xs" w="100%">
              <Group gap={6} wrap="nowrap">
                {unmaskedBlockers > 0 ? (
                  <ShieldAlert size={13} color="var(--mantine-color-red-6)" aria-hidden="true" />
                ) : (
                  <CheckCircle2 size={13} color="var(--mantine-color-teal-6)" aria-hidden="true" />
                )}
                <Text size="xs" fw={500}>
                  PII Policy Gate
                </Text>
              </Group>
              <Badge
                size="xs"
                variant="light"
                color={unmaskedBlockers > 0 ? 'red' : maskedColumnCount > 0 ? 'teal' : 'gray'}
              >
                {unmaskedBlockers > 0
                  ? `${unmaskedBlockers} unmasked`
                  : `${maskedColumnCount} col${maskedColumnCount === 1 ? '' : 's'} masked`}
              </Badge>
            </Group>
          </UnstyledButton>

          <UnstyledButton
            type="button"
            onClick={onOpenDryRun}
            style={{
              width: '100%',
              minHeight: 28,
              display: 'flex',
              alignItems: 'center',
              padding: '4px 6px',
              borderRadius: 6,
              textAlign: 'left',
            }}
          >
            <Group justify="space-between" wrap="nowrap" gap="xs" w="100%">
              <Group gap={6} wrap="nowrap">
                {previewData?.zeroPiiLeakVerified === true ? (
                  <CheckCircle2 size={13} color="var(--mantine-color-teal-6)" aria-hidden="true" />
                ) : previewData?.zeroPiiLeakVerified === false ? (
                  <AlertTriangle size={13} color="var(--mantine-color-orange-6)" aria-hidden="true" />
                ) : (
                  <Eye size={13} opacity={0.6} aria-hidden="true" />
                )}
                <Text size="xs" fw={500}>
                  Dry-Run Preview
                </Text>
              </Group>
              <Badge
                size="xs"
                variant="light"
                color={
                  previewData?.zeroPiiLeakVerified === true
                    ? 'teal'
                    : previewData?.zeroPiiLeakVerified === false
                      ? 'orange'
                      : 'gray'
                }
              >
                {previewData?.zeroPiiLeakVerified === true
                  ? '0 Leaks'
                  : previewData?.zeroPiiLeakVerified === false
                    ? 'Warnings'
                    : 'Not run'}
              </Badge>
            </Group>
          </UnstyledButton>
        </Stack>

        <Divider />

        {/* Always-reachable Actions */}
        <Stack gap="xs">
          <Button
            size="xs"
            variant="default"
            fullWidth
            leftSection={<Eye size={14} aria-hidden="true" />}
            loading={previewLoading}
            disabled={missingSource}
            onClick={onOpenDryRun}
          >
            Dry-Run Preview
          </Button>

          <Button
            size="sm"
            color={targetLoadMode === 'CLEAN_AND_LOAD' && needsTargetJdbc ? 'red' : 'indigo'}
            fullWidth
            leftSection={activeRun?.status === 'COMPLETED' ? <CheckCircle2 size={15} /> : <Play size={15} />}
            loading={launching || activeRun?.status === 'RUNNING'}
            disabled={!canRun || blocked || activeRun?.status === 'RUNNING'}
            onClick={onRequestStartMigration}
          >
            {activeRun?.status === 'COMPLETED'
              ? 'Run Migration Again'
              : !canRun
                ? 'Read-Only (VIEWER)'
                : isSaveAndRun
                  ? 'Save & Run Migration'
                  : 'Start Migration'}
          </Button>

          {needsTargetJdbc && targetUrl.trim() && (
            <Button
              size="xs"
              variant="subtle"
              color="gray"
              fullWidth
              leftSection={<Database size={13} aria-hidden="true" />}
              onClick={onOpenProvisionModal}
            >
              Provision Target Schema
            </Button>
          )}
        </Stack>

        {/* Live Run Status in Rail */}
        {activeRun && (
          <>
            <Divider />
            <Stack gap={6}>
              <Group justify="space-between" wrap="nowrap">
                <Text size="xs" fw={700}>
                  Active Run
                </Text>
                {activeRun.status === 'COMPLETED' ? (
                  <Badge size="xs" color="teal" variant="light" leftSection={<CheckCircle2 size={10} />}>
                    Completed
                  </Badge>
                ) : activeRun.status === 'FAILED' ? (
                  <Badge size="xs" color="red" variant="light" leftSection={<XCircle size={10} />}>
                    Failed
                  </Badge>
                ) : activeRun.status === 'ROLLED_BACK' ? (
                  <Badge size="xs" color="orange" variant="light" leftSection={<RotateCcw size={10} />}>
                    Rolled Back
                  </Badge>
                ) : (
                  <Badge size="xs" color="indigo" variant="light" leftSection={<Loader size={10} />}>
                    Migrating...
                  </Badge>
                )}
              </Group>

              {activeRun.status === 'RUNNING' && (
                <Stack gap={4}>
                  <Text size="11px" c="indigo" fw={600} truncate>
                    {activeRun.currentTable
                      ? `Copying & masking ${activeRun.currentTable}...`
                      : 'Initializing migration...'}
                  </Text>
                  <Progress value={100} animated striped size="xs" color="indigo" />
                  <Text size="11px" c="dimmed" className="sdg-num">
                    {activeRun.rowsEmitted.toLocaleString()} rows copied
                  </Text>
                </Stack>
              )}

              <Group gap={6} wrap="wrap">
                {activeRun.hasManifest && (
                  <Button
                    size="compact-xs"
                    color="orange"
                    variant="light"
                    leftSection={<RotateCcw size={12} aria-hidden="true" />}
                    loading={rollingBack}
                    disabled={activeRun.status === 'ROLLED_BACK'}
                    onClick={onRequestRollback}
                  >
                    {activeRun.status === 'ROLLED_BACK' ? 'Rolled Back' : 'Rollback Target DB'}
                  </Button>
                )}
                {activeRun.status === 'COMPLETED' && (
                  <Button size="compact-xs" variant="subtle" color="gray" onClick={onResetRun}>
                    Dismiss
                  </Button>
                )}
              </Group>
            </Stack>
          </>
        )}

        <StudioDisclosureBand
          title="CI / CLI Command"
          icon={<Terminal size={12} opacity={0.7} aria-hidden="true" />}
          rightActions={
            <CopyButton value={cliSnippet}>
              {({ copied, copy }) => (
                <Button
                  size="compact-xs"
                  variant="subtle"
                  color={copied ? 'teal' : 'gray'}
                  leftSection={copied ? <Check size={11} /> : <Copy size={11} />}
                  onClick={copy}
                >
                  {copied ? 'Copied' : 'Copy'}
                </Button>
              )}
            </CopyButton>
          }
        >
          <Code block fz="10.5px" style={{ overflowX: 'auto' }}>
            {cliSnippet}
          </Code>
        </StudioDisclosureBand>
      </Stack>
    </Paper>
  );
}
