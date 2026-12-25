import {
  Alert,
  Badge,
  Button,
  Code,
  CopyButton,
  Divider,
  Group,
  Modal,
  ScrollArea,
  Stack,
  Table,
  Text,
  Tooltip,
} from '@mantine/core';
import { Check, Copy, Download, Eye, FileArchive, RotateCcw, ShieldCheck } from 'lucide-react';
import { formatBytes, type RunStatusResponse } from '../../types';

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
  serverTruncated?: boolean;
  totalBytes?: number | null;
  shownLines?: number;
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
                {previewFile.serverTruncated && previewFile.totalBytes
                  ? `Preview · first 64 KB of ${formatBytes(previewFile.totalBytes)}`
                  : previewFile.totalBytes
                    ? `First ${previewFile.shownLines ?? 250} lines · ${formatBytes(previewFile.totalBytes)}`
                    : `First ${previewFile.shownLines ?? 250} lines`}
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
