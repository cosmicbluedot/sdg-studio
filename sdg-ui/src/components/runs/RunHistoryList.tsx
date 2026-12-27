import {
  Badge,
  Card,
  Divider,
  Group,
  Loader,
  Paper,
  ScrollArea,
  Stack,
  Text,
  ThemeIcon,
  Title,
  UnstyledButton,
} from '@mantine/core';
import { CheckCircle2, Clock, Play, RotateCcw, ShieldAlert, XCircle } from 'lucide-react';
import { formatRunTitle, isCopyMaskRun, type RunStatusResponse } from '../../types';

export function RunStatusBadge({ status }: { status: string }) {
  switch (status) {
    case 'COMPLETED':
      return (
        <Badge color="teal" variant="light" leftSection={<CheckCircle2 size={12} aria-hidden="true" />}>
          Completed
        </Badge>
      );
    case 'FAILED':
      return (
        <Badge color="red" variant="light" leftSection={<XCircle size={12} aria-hidden="true" />}>
          Failed
        </Badge>
      );
    case 'ROLLED_BACK':
      return (
        <Badge color="orange" variant="light" leftSection={<RotateCcw size={12} aria-hidden="true" />}>
          Rolled Back
        </Badge>
      );
    case 'CANCELLED':
      return (
        <Badge color="gray" variant="light" leftSection={<XCircle size={12} aria-hidden="true" />}>
          Cancelled
        </Badge>
      );
    case 'CANCELLING':
      return (
        <Badge color="orange" variant="light" leftSection={<Loader size={10} color="orange" aria-hidden="true" />}>
          Cancelling…
        </Badge>
      );
    case 'APPROVAL_PENDING':
      return (
        <Badge color="orange" variant="light" leftSection={<ShieldAlert size={12} aria-hidden="true" />}>
          Approval Pending
        </Badge>
      );
    case 'REJECTED':
      return (
        <Badge color="red" variant="light" leftSection={<XCircle size={12} aria-hidden="true" />}>
          Rejected
        </Badge>
      );
    case 'PENDING':
    case 'QUEUED':
      return (
        <Badge color="indigo" variant="light" leftSection={<Clock size={12} aria-hidden="true" />}>
          Queued
        </Badge>
      );
    default:
      return (
        <Badge color="indigo" variant="light" leftSection={<Loader size={10} aria-hidden="true" />}>
          Running
        </Badge>
      );
  }
}

export interface RunHistoryListProps {
  workspace: string;
  runs: RunStatusResponse[];
  selectedRunId: string | null;
  onSelectRun: (runId: string) => void;
}

export function RunHistoryList({ workspace, runs, selectedRunId, onSelectRun }: RunHistoryListProps) {
  return (
    <Card withBorder shadow="xs" padding="md">
      <Stack gap="sm">
        <Group justify="space-between">
          <Title order={5}>Project Runs ({runs.length})</Title>
          <Badge variant="outline" size="sm">
            {workspace}
          </Badge>
        </Group>

        <Divider />

        {runs.length === 0 ? (
          <Paper p="xl" radius="md" bg="var(--mantine-color-default-hover)" ta="center">
            <Text size="sm" fw={500}>
              No runs for {workspace} yet
            </Text>
            <Text size="xs" c="dimmed" mt={4}>
              Pick output formats above and click Run Generator to create your first dataset.
            </Text>
          </Paper>
        ) : (
          <ScrollArea mah={460} offsetScrollbars="y" type="auto" viewportProps={{ tabIndex: 0 }}>
            <Stack gap="xs" py={2}>
              {runs.map((run, idx) => {
                const active = selectedRunId === run.runId;
                const isMask = isCopyMaskRun(run);
                const seqNum = runs.length - idx;
                const rowCount =
                  run.copyMaskAudit?.totalRowsCopied ?? run.qualityReport?.totalRowsGenerated ?? run.rowsEmitted;
                const accentColor = isMask ? 'var(--mantine-color-teal-6)' : 'var(--mantine-color-indigo-6)';
                const seed = run.qualityReport?.seed;
                return (
                  <UnstyledButton
                    key={run.runId}
                    type="button"
                    aria-pressed={active}
                    onClick={() => onSelectRun(run.runId)}
                    style={{
                      width: '100%',
                      textAlign: 'left',
                      padding: 'var(--mantine-spacing-sm)',
                      borderRadius: 'var(--mantine-radius-md)',
                      border: `1px solid ${active ? accentColor : 'var(--sdg-border)'}`,
                      background: 'var(--sdg-surface-bg)',
                      boxShadow: active ? `inset 3px 0 0 ${accentColor}, var(--sdg-shadow-sm)` : undefined,
                    }}
                  >
                    <Group justify="space-between" wrap="nowrap" gap="xs" mb={4}>
                      <Group gap={6} wrap="nowrap" style={{ minWidth: 0 }}>
                        <ThemeIcon size="xs" radius="sm" variant="light" color={isMask ? 'teal' : 'indigo'}>
                          {isMask ? (
                            <ShieldAlert size={11} aria-hidden="true" />
                          ) : (
                            <Play size={11} aria-hidden="true" />
                          )}
                        </ThemeIcon>
                        <Text size="xs" fw={700} truncate>
                          {formatRunTitle(run, seqNum)}
                        </Text>
                      </Group>
                      <RunStatusBadge status={run.status} />
                    </Group>
                    <Group justify="space-between" mt={4} wrap="nowrap" gap="xs">
                      <Group gap={4} wrap="wrap">
                        {run.formats.map((f) => (
                          <Badge key={f} size="xs" variant="default">
                            {f}
                          </Badge>
                        ))}
                        {seed != null && (
                          <Badge size="xs" variant="outline" color="gray" className="sdg-num">
                            seed {seed}
                          </Badge>
                        )}
                        {isMask && (run.copyMaskAudit?.totalValuesMasked ?? 0) > 0 && (
                          <Badge size="xs" variant="light" color="teal">
                            {run.copyMaskAudit!.totalValuesMasked.toLocaleString()} masked
                          </Badge>
                        )}
                      </Group>
                      <Group gap={6} wrap="nowrap" style={{ flexShrink: 0 }}>
                        <Text size="xs" fw={600} className="sdg-num">
                          {rowCount.toLocaleString()} rows
                        </Text>
                        <Text size="xs" c="dimmed">
                          ·{' '}
                          {new Date(run.startedAt).toLocaleTimeString([], {
                            hour: '2-digit',
                            minute: '2-digit',
                          })}
                        </Text>
                      </Group>
                    </Group>
                  </UnstyledButton>
                );
              })}
            </Stack>
          </ScrollArea>
        )}
      </Stack>
    </Card>
  );
}
