import { Badge, Card, Group, Loader, Paper, ScrollArea, Stack, Text, ThemeIcon, Title } from '@mantine/core';
import { CheckCircle2, Play, RotateCcw, ShieldAlert, XCircle } from 'lucide-react';
import { formatRunTitle, isCopyMaskRun, type RunStatusResponse } from '../../types';

export function RunStatusBadge({ status, solid = false }: { status: string; solid?: boolean }) {
  const variant = solid ? 'filled' : 'light';
  switch (status) {
    case 'COMPLETED':
      return (
        <Badge color="teal" variant={variant} leftSection={<CheckCircle2 size={12} />}>
          Completed
        </Badge>
      );
    case 'FAILED':
      return (
        <Badge color="red" variant={variant} leftSection={<XCircle size={12} />}>
          Failed
        </Badge>
      );
    case 'ROLLED_BACK':
      return (
        <Badge color="orange" variant={variant} leftSection={<RotateCcw size={12} />}>
          Rolled Back
        </Badge>
      );
    default:
      return (
        <Badge color="indigo" variant={variant} leftSection={<Loader size={10} />}>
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
    <Card withBorder shadow="xs" padding="md" h="100%">
      <Stack gap="sm">
        <Group justify="space-between">
          <Title order={5}>Project Runs ({runs.length})</Title>
          <Badge variant="outline" size="sm">
            {workspace}
          </Badge>
        </Group>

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
          <ScrollArea mah={460}>
            <Stack gap="xs">
              {runs.map((run, idx) => {
                const active = selectedRunId === run.runId;
                const isMask = isCopyMaskRun(run);
                const seqNum = runs.length - idx;
                const rowCount =
                  run.copyMaskAudit?.totalRowsCopied ?? run.qualityReport?.totalRowsGenerated ?? run.rowsEmitted;
                return (
                  <Paper
                    key={run.runId}
                    withBorder
                    p="sm"
                    radius="md"
                    onClick={() => onSelectRun(run.runId)}
                    style={{
                      cursor: 'pointer',
                      borderColor: active
                        ? isMask
                          ? 'var(--mantine-color-teal-5)'
                          : 'var(--mantine-color-indigo-5)'
                        : undefined,
                      background: active
                        ? isMask
                          ? 'var(--mantine-color-teal-light)'
                          : 'var(--mantine-color-indigo-light)'
                        : undefined,
                    }}
                  >
                    <Group justify="space-between" wrap="nowrap" gap="xs" mb={4}>
                      <Group gap={6} wrap="nowrap" style={{ minWidth: 0 }}>
                        <ThemeIcon size="xs" radius="sm" variant="light" color={isMask ? 'teal' : 'indigo'}>
                          {isMask ? <ShieldAlert size={11} /> : <Play size={11} />}
                        </ThemeIcon>
                        <Text size="xs" fw={700} truncate>
                          {formatRunTitle(run, seqNum)}
                        </Text>
                      </Group>
                      <RunStatusBadge status={run.status} solid={active} />
                    </Group>
                    <Group justify="space-between" mt={4} wrap="nowrap" gap="xs">
                      <Group gap={4} wrap="wrap">
                        {run.formats.map((f) => (
                          <Badge key={f} size="xs" variant="default">
                            {f}
                          </Badge>
                        ))}
                        {isMask && (run.copyMaskAudit?.totalValuesMasked ?? 0) > 0 && (
                          <Badge size="xs" variant="light" color="teal">
                            {run.copyMaskAudit!.totalValuesMasked.toLocaleString()} masked
                          </Badge>
                        )}
                      </Group>
                      <Group gap={6} wrap="nowrap" style={{ flexShrink: 0 }}>
                        <Text size="xs" fw={600}>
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
                  </Paper>
                );
              })}
            </Stack>
          </ScrollArea>
        )}
      </Stack>
    </Card>
  );
}
