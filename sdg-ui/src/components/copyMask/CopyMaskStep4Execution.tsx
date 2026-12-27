import { Alert, Badge, Button, Code, CopyButton, Group, Paper, SimpleGrid, Stack, Table, Text } from '@mantine/core';
import { AlertTriangle, Check, CheckCircle2, Copy, Download, Eye, FileArchive, RotateCcw, XCircle } from 'lucide-react';
import { useRef } from 'react';
import { formatBytes, formatDurationBoth, type RunStatusResponse } from '../../types';
import { BulkLoadReportCard } from '../BulkLoadReportCard';
import { StudioDrawer } from '../ui';
import type { FetchedArtifactPreview } from './copyMaskPolicyBuilders';

interface CopyMaskRunAuditPanelProps {
  activeRun: RunStatusResponse | null;
  rollingBack: boolean;
  inspectArtifact: FetchedArtifactPreview | null;
  inspectLoading: string | null;
  onRequestRollback: () => void;
  onInspectFile: (runId: string, relPath: string) => void;
  onCloseInspect: () => void;
}

export function CopyMaskStep4Execution({
  activeRun,
  rollingBack,
  inspectArtifact,
  inspectLoading,
  onRequestRollback,
  onInspectFile,
  onCloseInspect,
}: CopyMaskRunAuditPanelProps) {
  const lastArtifactRef = useRef<FetchedArtifactPreview | null>(null);
  if (inspectArtifact) lastArtifactRef.current = inspectArtifact;
  const shownArtifact = inspectArtifact ?? lastArtifactRef.current;

  // Keep live running/queued progress strictly in the docked Pre-Flight rail to avoid duplicate execution cards.
  const hasDetailedAudit = Boolean(
    activeRun && (activeRun.error || activeRun.copyMaskAudit || activeRun.exportedFiles.length > 0)
  );
  if (!hasDetailedAudit && !inspectArtifact) return null;

  return (
    <>
      {activeRun && hasDetailedAudit && (
        <Paper withBorder p="md" radius="md">
          <Stack gap="md">
            <Group justify="space-between" wrap="wrap">
              <Group gap="xs" wrap="wrap">
                <Text size="sm" fw={700}>
                  Copy &amp; Mask Run Audit
                </Text>
                {activeRun.status === 'COMPLETED' ? (
                  <Badge color="teal" variant="light" leftSection={<CheckCircle2 size={12} />}>
                    Completed
                  </Badge>
                ) : activeRun.status === 'FAILED' ? (
                  <Badge color="red" variant="light" leftSection={<XCircle size={12} />}>
                    Failed
                  </Badge>
                ) : activeRun.status === 'ROLLED_BACK' ? (
                  <Badge color="orange" variant="light" leftSection={<RotateCcw size={12} />}>
                    Rolled Back
                  </Badge>
                ) : activeRun.status === 'CANCELLED' ? (
                  <Badge color="gray" variant="light" leftSection={<XCircle size={12} />}>
                    Cancelled
                  </Badge>
                ) : activeRun.status === 'CANCELLING' ? (
                  <Badge color="orange" variant="light">
                    Cancelling…
                  </Badge>
                ) : activeRun.status === 'APPROVAL_PENDING' ? (
                  <Badge color="orange" variant="light">
                    Approval Pending
                  </Badge>
                ) : activeRun.status === 'REJECTED' ? (
                  <Badge color="red" variant="light" leftSection={<XCircle size={12} />}>
                    Rejected
                  </Badge>
                ) : activeRun.status === 'PENDING' || activeRun.status === 'QUEUED' ? (
                  <Badge color="indigo" variant="light">
                    Queued
                  </Badge>
                ) : null}
                <CopyButton value={activeRun.runId}>
                  {({ copied, copy }) => (
                    <Button
                      size="compact-xs"
                      variant="outline"
                      color={copied ? 'teal' : 'gray'}
                      style={{ fontFamily: 'var(--mantine-font-family-monospace)' }}
                      rightSection={
                        copied ? <Check size={10} aria-hidden="true" /> : <Copy size={10} aria-hidden="true" />
                      }
                      onClick={copy}
                    >
                      {copied ? 'Copied ID' : activeRun.runId}
                    </Button>
                  )}
                </CopyButton>
              </Group>

              <Group gap="xs">
                {activeRun.exportedFiles.length > 0 && (
                  <Button
                    component="a"
                    href={`/api/v1/runs/${encodeURIComponent(activeRun.runId)}/download-zip`}
                    size="xs"
                    variant="light"
                    leftSection={<FileArchive size={13} />}
                  >
                    Download Artifacts (.zip)
                  </Button>
                )}
                {activeRun.hasManifest && (
                  <Button
                    size="xs"
                    color="orange"
                    variant="light"
                    leftSection={<RotateCcw size={13} />}
                    loading={rollingBack}
                    disabled={activeRun.status === 'ROLLED_BACK'}
                    onClick={onRequestRollback}
                  >
                    {activeRun.status === 'ROLLED_BACK' ? 'Rolled Back' : 'Rollback Target DB'}
                  </Button>
                )}
              </Group>
            </Group>

            {activeRun.error && (
              <Alert color="red" title="Migration Failed">
                {activeRun.error}
              </Alert>
            )}

            {activeRun.copyMaskAudit && (
              <Stack gap="md">
                {activeRun.copyMaskAudit.totalRowsCopied === 0 && (
                  <Alert
                    color="orange"
                    variant="light"
                    icon={<AlertTriangle size={16} />}
                    title="0 rows found in Source database"
                  >
                    <Text size="xs">
                      The selected source table(s) currently have 0 matching rows. Load rows into the source DB first or
                      review your <code>WHERE</code> filters.
                    </Text>
                  </Alert>
                )}
                <SimpleGrid cols={{ base: 2, sm: 5 }} spacing="sm">
                  <Paper withBorder p="sm" radius="md">
                    <Text size="xs" c="dimmed">
                      Rows Copied
                    </Text>
                    <Text fw={700} size="lg" className="sdg-num">
                      {activeRun.copyMaskAudit.totalRowsCopied.toLocaleString()}
                    </Text>
                  </Paper>
                  <Paper withBorder p="sm" radius="md">
                    <Text size="xs" c="dimmed">
                      PII Values Masked
                    </Text>
                    <Text fw={700} size="lg" c="teal" className="sdg-num">
                      {activeRun.copyMaskAudit.totalValuesMasked.toLocaleString()}
                    </Text>
                  </Paper>
                  <Paper withBorder p="sm" radius="md">
                    <Text size="xs" c="dimmed">
                      Throughput
                    </Text>
                    <Text fw={700} size="lg" c="indigo" className="sdg-num">
                      {Math.round(activeRun.copyMaskAudit.rowsPerSecond ?? 0).toLocaleString()} rows/s
                    </Text>
                    <Text size="xs" c="dimmed">
                      {activeRun.copyMaskAudit.parallelismUsed ?? 1}x workers ·{' '}
                      {formatDurationBoth(activeRun.copyMaskAudit.durationMs ?? 0)}
                    </Text>
                  </Paper>
                  <Paper withBorder p="sm" radius="md">
                    <Text size="xs" c="dimmed">
                      PII Leak Audit
                    </Text>
                    <Text fw={700} size="lg" c={activeRun.copyMaskAudit.piiLeakChecksFailed === 0 ? 'teal' : 'orange'}>
                      {activeRun.copyMaskAudit.piiLeakChecksFailed === 0
                        ? '0 Leaks ✓'
                        : `${activeRun.copyMaskAudit.piiLeakChecksFailed} Warning`}
                    </Text>
                  </Paper>
                  <Paper withBorder p="sm" radius="md">
                    <Text size="xs" c="dimmed">
                      FK Mode
                    </Text>
                    <Text fw={700} size="sm" mt={4}>
                      {activeRun.copyMaskAudit.fkMode}
                    </Text>
                  </Paper>
                </SimpleGrid>

                <Table striped withTableBorder fz="xs">
                  <Table.Thead>
                    <Table.Tr>
                      <Table.Th>Table</Table.Th>
                      <Table.Th ta="right">Rows Copied</Table.Th>
                      {activeRun.postLoadCounts && Object.keys(activeRun.postLoadCounts).length > 0 && (
                        <Table.Th ta="right">Target Live DB Count</Table.Th>
                      )}
                    </Table.Tr>
                  </Table.Thead>
                  <Table.Tbody>
                    {Object.entries(activeRun.copyMaskAudit.rowsByTable).map(([tbl, cnt]) => (
                      <Table.Tr key={tbl}>
                        <Table.Td ff="monospace" fw={500}>
                          {tbl}
                        </Table.Td>
                        <Table.Td ta="right" fw={600}>
                          {cnt.toLocaleString()}
                        </Table.Td>
                        {activeRun.postLoadCounts && Object.keys(activeRun.postLoadCounts).length > 0 && (
                          <Table.Td ta="right">
                            <Badge size="xs" color="teal" variant="light">
                              {(activeRun.postLoadCounts[tbl] ?? 0).toLocaleString()}
                            </Badge>
                          </Table.Td>
                        )}
                      </Table.Tr>
                    ))}
                  </Table.Tbody>
                </Table>

                <BulkLoadReportCard report={activeRun.copyMaskAudit.bulkLoadReport ?? activeRun.bulkLoadReport} />

                {activeRun.copyMaskAudit.maskedColumns.length > 0 && (
                  <div>
                    <Text size="xs" fw={700} tt="uppercase" c="dimmed" mb={6}>
                      Compliance Audit — Masked Columns ({activeRun.copyMaskAudit.maskedColumns.length})
                    </Text>
                    <Group gap={6}>
                      {activeRun.copyMaskAudit.maskedColumns.map((mc) => (
                        <Badge key={mc} size="xs" color="teal" variant="outline">
                          {mc}
                        </Badge>
                      ))}
                    </Group>
                  </div>
                )}

                {activeRun.exportedFiles.length > 0 && (
                  <div>
                    <Text size="xs" fw={700} tt="uppercase" c="dimmed" mb={6}>
                      Exported Masked Artifacts ({activeRun.exportedFiles.length})
                    </Text>
                    <Group gap="xs" wrap="wrap">
                      {activeRun.exportedFiles.map((path) => {
                        const canInspect = !path.toLowerCase().endsWith('.parquet');
                        return (
                          <Paper key={path} withBorder px="xs" py={4} radius="sm">
                            <Group gap={6} wrap="nowrap">
                              <Text size="xs" ff="monospace">
                                {path}
                              </Text>
                              {canInspect && (
                                <Button
                                  size="compact-xs"
                                  variant="subtle"
                                  leftSection={<Eye size={11} />}
                                  loading={inspectLoading === path}
                                  onClick={() => onInspectFile(activeRun.runId, path)}
                                >
                                  Inspect
                                </Button>
                              )}
                              <Button
                                component="a"
                                href={`/api/v1/runs/${encodeURIComponent(activeRun.runId)}/files/${path}`}
                                size="compact-xs"
                                variant="light"
                                leftSection={<Download size={11} />}
                              >
                                Download
                              </Button>
                            </Group>
                          </Paper>
                        );
                      })}
                    </Group>
                  </div>
                )}
              </Stack>
            )}
          </Stack>
        </Paper>
      )}

      <StudioDrawer
        opened={inspectArtifact != null}
        onClose={onCloseInspect}
        tier="wide"
        fillHeight
        title={
          shownArtifact ? (
            <Text fw={700} ff="monospace" size="sm">
              {shownArtifact.path}
            </Text>
          ) : (
            'Artifact Preview'
          )
        }
        badge={
          shownArtifact?.truncated ? (
            <Badge size="xs" color="gray" variant="light">
              {shownArtifact.serverTruncated && shownArtifact.totalBytes
                ? `Preview · first 64 KB of ${formatBytes(shownArtifact.totalBytes)}`
                : `First ${shownArtifact.shownLines ?? 250} lines`}
            </Badge>
          ) : null
        }
        headerActions={
          shownArtifact ? (
            <CopyButton value={shownArtifact.content}>
              {({ copied, copy }) => (
                <Button
                  size="compact-xs"
                  variant="light"
                  color={copied ? 'teal' : 'indigo'}
                  leftSection={copied ? <Check size={12} /> : <Copy size={12} />}
                  onClick={copy}
                >
                  {copied ? 'Copied' : 'Copy Preview'}
                </Button>
              )}
            </CopyButton>
          ) : null
        }
      >
        {shownArtifact && (
          <Code block style={{ flex: 1, minHeight: 0, overflow: 'auto' }}>
            {shownArtifact.content}
          </Code>
        )}
      </StudioDrawer>
    </>
  );
}
