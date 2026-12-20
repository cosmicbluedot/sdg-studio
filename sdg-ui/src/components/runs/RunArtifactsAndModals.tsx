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
  ScrollArea,
  SegmentedControl,
  Stack,
  Table,
  Text,
  ThemeIcon,
  Tooltip,
} from '@mantine/core';
import { Check, Copy, Download, Eye, FileArchive, GitBranch, RefreshCw, RotateCcw, ShieldCheck } from 'lucide-react';
import { formatBytes, type GraphPreviewResponse, type RunStatusResponse } from '../../types';
import { withStableKeys } from '../../utils/listKeys';

const CATEGORY_ORDER: Record<string, number> = {
  SQL: 0,
  CSV: 1,
  JSON: 2,
  NDJSON: 3,
  PARQUET: 4,
  REPORT: 5,
  OTHER: 6,
};

const CATEGORY_COLORS: Record<string, string> = {
  SQL: 'indigo',
  CSV: 'teal',
  JSON: 'gray',
  NDJSON: 'gray',
  PARQUET: 'gray',
  BULK_SCRIPT: 'gray',
  REPORT: 'orange',
  OTHER: 'gray',
};

export interface ArtifactPreviewFile {
  path: string;
  content: string;
  truncated: boolean;
}

export function RunHeaderActionButtons({ run }: { run: RunStatusResponse }) {
  return (
    <Group gap="xs" wrap="nowrap" style={{ flexShrink: 0 }}>
      {(run.status === 'COMPLETED' || run.copyMaskAudit) && (
        <Tooltip label="Open integrity-hashed PII compliance attestation (print to PDF)" withArrow>
          <Button
            component="a"
            href={`/api/v1/runs/${encodeURIComponent(run.runId)}/attestation?format=html`}
            target="_blank"
            rel="noopener noreferrer"
            size="xs"
            variant="default"
            leftSection={<ShieldCheck size={14} />}
          >
            Attestation
          </Button>
        </Tooltip>
      )}
      {run.exportedFiles.length > 0 && (
        <Button
          component="a"
          href={`/api/v1/runs/${encodeURIComponent(run.runId)}/download-zip`}
          size="xs"
          leftSection={<FileArchive size={14} />}
        >
          Download All (.zip)
        </Button>
      )}
    </Group>
  );
}

export interface RunDownloadsPanelProps {
  run: RunStatusResponse;
  previewLoadingPath: string | null;
  onInspectArtifact: (runId: string, path: string) => void;
}

export function RunDownloadsPanel({ run, previewLoadingPath, onInspectArtifact }: RunDownloadsPanelProps) {
  if ((run.fileDetails ?? []).length === 0 && run.exportedFiles.length === 0) {
    return (
      <Text size="sm" c="dimmed">
        No downloadable files for this run.
      </Text>
    );
  }

  const sortedFiles = [
    ...(run.fileDetails ?? run.exportedFiles.map((p) => ({ path: p, category: 'OTHER', sizeBytes: 0 }))),
  ].sort((a, b) => {
    const orderDiff = (CATEGORY_ORDER[a.category] ?? 9) - (CATEGORY_ORDER[b.category] ?? 9);
    return orderDiff !== 0 ? orderDiff : a.path.localeCompare(b.path);
  });

  return (
    <ScrollArea mah={320}>
      <Table striped highlightOnHover withTableBorder fz="xs">
        <Table.Thead>
          <Table.Tr>
            <Table.Th>Type</Table.Th>
            <Table.Th>File</Table.Th>
            <Table.Th ta="right">Size</Table.Th>
            <Table.Th w={175} />
          </Table.Tr>
        </Table.Thead>
        <Table.Tbody>
          {sortedFiles.map((file) => {
            const canInspect = file.category !== 'PARQUET';
            return (
              <Table.Tr key={file.path}>
                <Table.Td>
                  <Badge size="xs" color={CATEGORY_COLORS[file.category] ?? 'gray'} variant="light">
                    {file.category}
                  </Badge>
                </Table.Td>
                <Table.Td ff="monospace">{file.path}</Table.Td>
                <Table.Td ta="right" c="dimmed">
                  {file.sizeBytes > 0 ? formatBytes(file.sizeBytes) : '—'}
                </Table.Td>
                <Table.Td>
                  <Group gap={4} justify="flex-end" wrap="nowrap">
                    {canInspect && (
                      <Button
                        size="compact-xs"
                        variant="subtle"
                        leftSection={<Eye size={12} />}
                        loading={previewLoadingPath === file.path}
                        onClick={() => onInspectArtifact(run.runId, file.path)}
                      >
                        Inspect
                      </Button>
                    )}
                    <Button
                      component="a"
                      href={`/api/v1/runs/${encodeURIComponent(run.runId)}/files/${file.path}`}
                      size="compact-xs"
                      variant="light"
                      leftSection={<Download size={12} />}
                    >
                      Download
                    </Button>
                  </Group>
                </Table.Td>
              </Table.Tr>
            );
          })}
        </Table.Tbody>
      </Table>
    </ScrollArea>
  );
}

export interface RunRollbackPanelProps {
  run: RunStatusResponse;
  rollingBack: boolean;
  onRollback: (run: RunStatusResponse) => void;
}

export function RunRollbackPanel({ run, rollingBack, onRollback }: RunRollbackPanelProps) {
  return (
    <Stack gap="sm">
      <Alert color="orange" title="Surgical Run Rollback">
        Deletes ONLY the primary keys recorded by <b>{run.runId}</b> in reverse foreign-key order across{' '}
        <b>{(run.manifestDataSources ?? ['default']).join(', ')}</b>. Teammates&apos; existing rows remain untouched.
      </Alert>
      <Text size="xs" c="dimmed">
        Uses the Direct DB target credentials configured above (select Direct DB above if you need to adjust
        URLs/passwords).
      </Text>
      <Divider />
      <Group justify="flex-end">
        <Button
          color="orange"
          leftSection={<RotateCcw size={14} />}
          loading={rollingBack}
          disabled={run.status === 'ROLLED_BACK'}
          onClick={() => onRollback(run)}
        >
          {run.status === 'ROLLED_BACK'
            ? 'Already Rolled Back'
            : `Rollback ${(run.manifestDataSources?.length ?? 1) > 1 ? 'All Databases' : 'This Run'}`}
        </Button>
      </Group>
    </Stack>
  );
}

export interface ArtifactPreviewModalProps {
  previewFile: ArtifactPreviewFile | null;
  onClose: () => void;
}

export function ArtifactPreviewModal({ previewFile, onClose }: ArtifactPreviewModalProps) {
  return (
    <Modal
      opened={previewFile != null}
      onClose={onClose}
      size="xl"
      title={
        previewFile ? (
          <Group gap="xs">
            <Text fw={700} ff="monospace" size="sm">
              {previewFile.path}
            </Text>
            {previewFile.truncated && (
              <Badge size="xs" color="gray" variant="light">
                First 250 lines
              </Badge>
            )}
          </Group>
        ) : null
      }
    >
      {previewFile && (
        <Stack gap="sm">
          <Group justify="flex-end">
            <CopyButton value={previewFile.content}>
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
            <Code block className="sdg-code-editor">
              {previewFile.content}
            </Code>
          </ScrollArea.Autosize>
        </Stack>
      )}
    </Modal>
  );
}

export interface ConnectedGraphPreviewModalProps {
  workspace: string;
  opened: boolean;
  onClose: () => void;
  rowsPerTable: number;
  onRowsPerTableChange: (n: number) => void;
  loading: boolean;
  data: GraphPreviewResponse | null;
  onReload: (rowsPerTable: number) => void;
}

export function ConnectedGraphPreviewModal({
  workspace,
  opened,
  onClose,
  rowsPerTable,
  onRowsPerTableChange,
  loading,
  data,
  onReload,
}: ConnectedGraphPreviewModalProps) {
  return (
    <Modal
      opened={opened}
      onClose={onClose}
      size="90%"
      title={
        <Group gap="xs">
          <ThemeIcon size="sm" variant="light" color="gray">
            <GitBranch size={14} />
          </ThemeIcon>
          <Text fw={700} size="sm">
            Connected Multi-Table Preview — {workspace}
          </Text>
          <Badge size="xs" color="gray" variant="light">
            Parent → Child FK Consistent
          </Badge>
        </Group>
      }
    >
      <Stack gap="md">
        <Group justify="space-between" wrap="wrap">
          <Text size="xs" c="dimmed">
            Generates a lightweight FK-consistent sample slice across all tables (or your active subset) in topological
            order so you can verify parent PKs match child FKs before running a full load.
          </Text>
          <Group gap="xs">
            <SegmentedControl
              size="xs"
              value={String(rowsPerTable)}
              onChange={(v) => {
                const n = Number(v);
                onRowsPerTableChange(n);
                onReload(n);
              }}
              data={[
                { label: '3 rows/table', value: '3' },
                { label: '4 rows/table', value: '4' },
                { label: '8 rows/table', value: '8' },
              ]}
            />
            <Button
              size="xs"
              variant="light"
              leftSection={<RefreshCw size={13} />}
              loading={loading}
              onClick={() => onReload(rowsPerTable)}
            >
              Regenerate
            </Button>
          </Group>
        </Group>

        {loading ? (
          <Stack align="center" justify="center" py="xl" gap="xs">
            <Loader size="sm" color="gray" />
            <Text size="xs" c="dimmed">
              Generating connected parent + child preview slice...
            </Text>
          </Stack>
        ) : data && data.tables.length > 0 ? (
          <ScrollArea.Autosize mah={580}>
            <Stack gap="md">
              {data.tables.map((tbl, idx) => (
                <Paper key={tbl.table} withBorder p="sm" radius="md">
                  <Group justify="space-between" mb="xs">
                    <Group gap="xs">
                      <Badge size="xs" color="indigo" variant="filled">
                        #{idx + 1}
                      </Badge>
                      <Text size="sm" fw={700} ff="monospace">
                        {tbl.table}
                      </Text>
                    </Group>
                    <Badge size="xs" variant="light" color="teal">
                      {tbl.rows.length} sample row{tbl.rows.length === 1 ? '' : 's'}
                    </Badge>
                  </Group>
                  <ScrollArea type="auto">
                    <Table striped withTableBorder fz="xs" style={{ whiteSpace: 'nowrap' }}>
                      <Table.Thead>
                        <Table.Tr>
                          {tbl.columns.map((c) => (
                            <Table.Th key={c} ff="monospace">
                              {c}
                            </Table.Th>
                          ))}
                        </Table.Tr>
                      </Table.Thead>
                      <Table.Tbody>
                        {withStableKeys(tbl.rows, (row) =>
                          tbl.columns.map((c) => String(row[c] ?? '')).join('\x1f')
                        ).map(({ item: row, key }) => (
                          <Table.Tr key={key}>
                            {tbl.columns.map((c) => {
                              const val = row[c];
                              return (
                                <Table.Td key={c} ff="monospace">
                                  {val === null || val === undefined ? (
                                    <Text span c="dimmed" fs="italic" fz="xs">
                                      NULL
                                    </Text>
                                  ) : (
                                    String(val)
                                  )}
                                </Table.Td>
                              );
                            })}
                          </Table.Tr>
                        ))}
                      </Table.Tbody>
                    </Table>
                  </ScrollArea>
                </Paper>
              ))}
            </Stack>
          </ScrollArea.Autosize>
        ) : (
          <Text size="sm" c="dimmed" ta="center" py="lg">
            No preview rows generated.
          </Text>
        )}
      </Stack>
    </Modal>
  );
}
