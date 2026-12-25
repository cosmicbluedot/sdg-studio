import {
  Alert,
  Badge,
  Button,
  Code,
  CopyButton,
  Divider,
  Group,
  Loader,
  Modal,
  Paper,
  Progress,
  ScrollArea,
  SimpleGrid,
  Stack,
  Table,
  Text,
} from '@mantine/core';
import {
  AlertTriangle,
  Check,
  CheckCircle2,
  Copy,
  Download,
  Eye,
  FileArchive,
  Play,
  RotateCcw,
  XCircle,
} from 'lucide-react';
import { formatBytes, formatDurationBoth, type RunStatusResponse } from '../../types';
import { BulkLoadReportCard } from '../BulkLoadReportCard';
import type { FetchedArtifactPreview } from './copyMaskPolicyBuilders';

interface CopyMaskStep4ExecutionProps {
  sourceUrl: string;
  targetUrl: string;
  needsTargetJdbc: boolean;
  maskedColumnCount: number;
  dryRunVerified: boolean | null;
  launching: boolean;
  rollingBack: boolean;
  canRun?: boolean;
  activeRun: RunStatusResponse | null;
  cliSnippet: string;
  inspectArtifact: FetchedArtifactPreview | null;
  inspectLoading: string | null;
  onJumpToStep: (step: number) => void;
  onStartMigration: () => void;
  onResetRun: () => void;
  onRollback: () => void;
  onInspectFile: (runId: string, relPath: string) => void;
  onCloseInspect: () => void;
  onBack: () => void;
}

export function CopyMaskStep4Execution({
  sourceUrl,
  targetUrl,
  needsTargetJdbc,
  maskedColumnCount,
  dryRunVerified,
  launching,
  rollingBack,
  canRun = true,
  activeRun,
  cliSnippet,
  inspectArtifact,
  inspectLoading,
  onJumpToStep,
  onStartMigration,
  onResetRun,
  onRollback,
  onInspectFile,
  onCloseInspect,
  onBack,
}: CopyMaskStep4ExecutionProps) {
  const missingSource = !sourceUrl.trim();
  const missingTarget = needsTargetJdbc && !targetUrl.trim();
  const blocked = missingSource || missingTarget;

  return (
    <>
      <Stack gap="md">
        <Group justify="space-between" align="flex-start" wrap="nowrap" gap="md">
          <div style={{ flex: 1, minWidth: 0 }}>
            <Text size="sm" fw={700}>
              Execute Copy &amp; Mask Migration
            </Text>
            <Text size="xs" c="dimmed">
              Streams masked rows asynchronously on a Virtual Thread with live progress, post-load{' '}
              <Code>SELECT COUNT(*)</Code> verification, and surgical Rollback.
            </Text>
          </div>
          <Group gap="xs" wrap="nowrap" style={{ flexShrink: 0 }}>
            {activeRun?.status === 'COMPLETED' && (
              <Button variant="default" size="sm" leftSection={<RotateCcw size={14} />} onClick={onResetRun}>
                New Run
              </Button>
            )}
            <Button
              color="indigo"
              size="sm"
              leftSection={activeRun?.status === 'COMPLETED' ? <CheckCircle2 size={15} /> : <Play size={15} />}
              loading={launching || activeRun?.status === 'RUNNING'}
              disabled={!canRun || activeRun?.status === 'COMPLETED' || blocked}
              onClick={onStartMigration}
            >
              {activeRun?.status === 'COMPLETED'
                ? 'Migration Completed'
                : canRun
                  ? 'Start Migration'
                  : 'Read-Only (VIEWER)'}
            </Button>
          </Group>
        </Group>

        {/* Pre-flight readiness strip with 1-click jump back to incomplete steps */}
        <Paper withBorder p="xs" radius="md">
          <Group gap="xs" wrap="wrap" justify="space-between">
            <Group gap="xs" wrap="wrap">
              <Text size="xs" fw={600} c="dimmed">
                Pre-Flight:
              </Text>
              <Badge
                size="sm"
                variant="light"
                color={missingSource ? 'orange' : 'teal'}
                style={{ cursor: missingSource ? 'pointer' : 'default' }}
                onClick={missingSource ? () => onJumpToStep(0) : undefined}
              >
                {missingSource ? 'Source DB missing (Step 1)' : 'Source DB ready'}
              </Badge>
              <Badge
                size="sm"
                variant="light"
                color={missingTarget ? 'orange' : needsTargetJdbc ? 'teal' : 'gray'}
                style={{ cursor: missingTarget ? 'pointer' : 'default' }}
                onClick={missingTarget ? () => onJumpToStep(0) : undefined}
              >
                {missingTarget
                  ? 'Target DB missing (Step 1)'
                  : needsTargetJdbc
                    ? 'Target DB ready'
                    : 'File export only'}
              </Badge>
              <Badge
                size="sm"
                variant="light"
                color={maskedColumnCount > 0 ? 'teal' : 'orange'}
                style={{ cursor: 'pointer' }}
                onClick={() => onJumpToStep(1)}
              >
                {maskedColumnCount > 0
                  ? `${maskedColumnCount} PII col${maskedColumnCount === 1 ? '' : 's'} masked`
                  : '0 PII cols masked (Step 2)'}
              </Badge>
              <Badge
                size="sm"
                variant="light"
                color={dryRunVerified === true ? 'teal' : dryRunVerified === false ? 'orange' : 'gray'}
                style={{ cursor: 'pointer' }}
                onClick={() => onJumpToStep(2)}
              >
                {dryRunVerified === true
                  ? 'Dry-Run verified (0 leaks)'
                  : dryRunVerified === false
                    ? 'Dry-Run warning (Step 3)'
                    : 'Dry-Run skipped (Step 3)'}
              </Badge>
            </Group>
          </Group>
        </Paper>

        {blocked && (
          <Alert color="orange" variant="light" py={8}>
            <Text size="xs">
              {missingSource && missingTarget
                ? 'Enter Source and Target JDBC URLs in Step 1 (or disable Direct DB format) before starting a migration.'
                : missingSource
                  ? 'Enter a Source JDBC URL in Step 1 before starting a migration.'
                  : 'Enter a Target JDBC URL in Step 1 (or uncheck Direct DB format) before starting a migration.'}
            </Text>
          </Alert>
        )}

        {activeRun && (
          <Paper withBorder p="md" radius="md">
            <Stack gap="md">
              <Group justify="space-between" wrap="wrap">
                <Group gap="xs" wrap="wrap">
                  <Text size="sm" fw={700}>
                    Copy &amp; Mask Run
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
                  ) : (
                    <Badge color="indigo" variant="light" leftSection={<Loader size={10} />}>
                      Migrating...
                    </Badge>
                  )}
                  <CopyButton value={activeRun.runId}>
                    {({ copied, copy }) => (
                      <Badge
                        size="xs"
                        variant="outline"
                        color={copied ? 'teal' : 'gray'}
                        style={{
                          cursor: 'pointer',
                          textTransform: 'none',
                          fontFamily: 'var(--mantine-font-family-monospace)',
                        }}
                        rightSection={copied ? <Check size={10} /> : <Copy size={10} />}
                        onClick={copy}
                      >
                        {copied ? 'Copied ID' : activeRun.runId}
                      </Badge>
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
                      onClick={onRollback}
                    >
                      {activeRun.status === 'ROLLED_BACK' ? 'Rolled Back' : 'Rollback Target DB'}
                    </Button>
                  )}
                </Group>
              </Group>

              {activeRun.status === 'RUNNING' && (
                <Stack gap={4}>
                  <Group justify="space-between">
                    <Text size="xs" fw={600} c="indigo">
                      {activeRun.currentTable
                        ? `Copying & masking ${activeRun.currentTable}...`
                        : 'Initializing migration...'}
                    </Text>
                    <Text size="xs" c="dimmed">
                      {activeRun.rowsEmitted.toLocaleString()} rows copied
                    </Text>
                  </Group>
                  <Progress value={100} animated striped size="sm" color="indigo" />
                </Stack>
              )}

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
                        Copy &amp; Mask reads live rows directly from the Source database. The selected source table(s)
                        currently have 0 matching rows — if you generated data in <b>Generate &amp; Runs</b> with{' '}
                        <b>SQL Script</b> only, also select <b>Direct DB (JDBC)</b> to load rows into the database first
                        (or review your <code>WHERE</code> filter).
                      </Text>
                    </Alert>
                  )}
                  <SimpleGrid cols={{ base: 2, sm: 5 }} spacing="sm">
                    <Paper withBorder p="sm" radius="md">
                      <Text size="xs" c="dimmed">
                        Rows Copied
                      </Text>
                      <Text fw={700} size="lg">
                        {activeRun.copyMaskAudit.totalRowsCopied.toLocaleString()}
                      </Text>
                    </Paper>
                    <Paper withBorder p="sm" radius="md">
                      <Text size="xs" c="dimmed">
                        PII Values Masked
                      </Text>
                      <Text fw={700} size="lg" c="teal">
                        {activeRun.copyMaskAudit.totalValuesMasked.toLocaleString()}
                      </Text>
                    </Paper>
                    <Paper withBorder p="sm" radius="md">
                      <Text size="xs" c="dimmed">
                        Throughput
                      </Text>
                      <Text fw={700} size="lg" c="indigo">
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
                      <Text
                        fw={700}
                        size="lg"
                        c={activeRun.copyMaskAudit.piiLeakChecksFailed === 0 ? 'teal' : 'orange'}
                      >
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

        <Divider />

        <Paper withBorder p="sm" radius="md">
          <Group justify="space-between" mb={6}>
            <Text size="xs" fw={700} tt="uppercase" c="dimmed">
              CI/CD &amp; Scheduled Refresh CLI Command
            </Text>
            <CopyButton value={cliSnippet}>
              {({ copied, copy }) => (
                <Button
                  size="compact-xs"
                  variant="subtle"
                  color={copied ? 'teal' : 'gray'}
                  leftSection={copied ? <Check size={12} /> : <Copy size={12} />}
                  onClick={copy}
                >
                  {copied ? 'Copied' : 'Copy Command'}
                </Button>
              )}
            </CopyButton>
          </Group>
          <Code block>{cliSnippet}</Code>
        </Paper>

        <Group justify="flex-start">
          <Button variant="default" size="xs" onClick={onBack}>
            Back to Preview
          </Button>
        </Group>
      </Stack>

      <Modal
        opened={inspectArtifact != null}
        onClose={onCloseInspect}
        size="xl"
        title={
          inspectArtifact ? (
            <Group gap="xs">
              <Text fw={700} ff="monospace" size="sm">
                {inspectArtifact.path}
              </Text>
              {inspectArtifact.truncated && (
                <Badge size="xs" color="gray" variant="light">
                  {inspectArtifact.serverTruncated && inspectArtifact.totalBytes
                    ? `Preview · first 64 KB of ${formatBytes(inspectArtifact.totalBytes)}`
                    : `First ${inspectArtifact.shownLines ?? 250} lines`}
                </Badge>
              )}
            </Group>
          ) : null
        }
      >
        {inspectArtifact && (
          <Stack gap="sm">
            <Group justify="flex-end">
              <CopyButton value={inspectArtifact.content}>
                {({ copied, copy }) => (
                  <Button
                    size="xs"
                    variant="light"
                    color={copied ? 'teal' : 'indigo'}
                    leftSection={copied ? <Check size={13} /> : <Copy size={13} />}
                    onClick={copy}
                  >
                    {copied ? 'Copied' : 'Copy Preview'}
                  </Button>
                )}
              </CopyButton>
            </Group>
            <ScrollArea.Autosize mah={520}>
              <Code block>{inspectArtifact.content}</Code>
            </ScrollArea.Autosize>
          </Stack>
        )}
      </Modal>
    </>
  );
}
