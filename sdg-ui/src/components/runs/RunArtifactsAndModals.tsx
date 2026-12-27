import {
  Alert,
  Badge,
  Button,
  Code,
  CopyButton,
  Divider,
  Group,
  ScrollArea,
  Stack,
  Table,
  Text,
  Tooltip,
} from '@mantine/core';
import { Check, Copy, Download, Eye, FileArchive, RotateCcw, ShieldCheck, Terminal } from 'lucide-react';
import { useRef } from 'react';
import { formatBytes, type ParquetPreviewResponse, type RunStatusResponse } from '../../types';
import { PreviewDataTable } from '../preview/PreviewDataTable';
import { StudioDrawer } from '../ui';

const CATEGORY_ORDER: Record<string, number> = {
  SQL: 0,
  CSV: 1,
  JSON: 2,
  NDJSON: 3,
  PARQUET: 4,
  DELTA: 5,
  CDC_DEBEZIUM: 6,
  DOCUMENT_NDJSON: 7,
  ELASTICSEARCH_BULK: 8,
  PLUGIN: 9,
  REPORT: 10,
  OTHER: 11,
};

const CATEGORY_COLORS: Record<string, string> = {
  SQL: 'indigo',
  CSV: 'teal',
  JSON: 'gray',
  NDJSON: 'gray',
  PARQUET: 'gray',
  DELTA: 'teal',
  CDC_DEBEZIUM: 'indigo',
  DOCUMENT_NDJSON: 'indigo',
  ELASTICSEARCH_BULK: 'indigo',
  PLUGIN: 'violet',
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
  parquetPreview?: ParquetPreviewResponse | null;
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
  onOpenSqlWorkbench?: (runId: string, path: string) => void;
}

export function RunDownloadsPanel({
  run,
  previewLoadingPath,
  onInspectArtifact,
  onOpenSqlWorkbench,
}: RunDownloadsPanelProps) {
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
      <section
        // biome-ignore lint/a11y/noNoninteractiveTabindex: Keyboard-scrollable overflow data region (WCAG 2.1.1)
        tabIndex={0}
        aria-label="Run downloadable artifacts"
        className="sdg-table-region"
      >
        <Table striped highlightOnHover withTableBorder fz="xs">
          <Table.Thead>
            <Table.Tr>
              <Table.Th>Type</Table.Th>
              <Table.Th>File</Table.Th>
              <Table.Th ta="right">Size</Table.Th>
              <Table.Th w={280} />
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {sortedFiles.map((file) => {
              const canInspect = true;
              const isQueryable =
                typeof WebAssembly !== 'undefined' &&
                Boolean(onOpenSqlWorkbench) &&
                (file.category === 'PARQUET' || file.category === 'CSV' || /\.(parquet|pq|csv)$/i.test(file.path));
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
                      {isQueryable && onOpenSqlWorkbench && (
                        <Button
                          size="compact-xs"
                          variant="light"
                          color="indigo"
                          leftSection={<Terminal size={12} aria-hidden="true" />}
                          onClick={() => onOpenSqlWorkbench(run.runId, file.path)}
                        >
                          Query in SQL Workbench
                        </Button>
                      )}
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
      </section>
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
  const lastPreviewRef = useRef<ArtifactPreviewFile | null>(null);
  if (previewFile) lastPreviewRef.current = previewFile;
  const shownFile = previewFile ?? lastPreviewRef.current;
  const pq = shownFile?.parquetPreview ?? null;
  const pqColumns = pq ? (pq.schema.length > 0 ? pq.schema.map((c) => c.name) : Object.keys(pq.rows[0] ?? {})) : [];
  const copyPayload = pq ? JSON.stringify(pq.rows, null, 2) : (shownFile?.content ?? '');

  return (
    <StudioDrawer
      opened={previewFile != null}
      onClose={onClose}
      tier="wide"
      fillHeight
      title={
        shownFile ? (
          <Text fw={700} ff="monospace" size="sm">
            {shownFile.path}
          </Text>
        ) : (
          'Artifact Preview'
        )
      }
      badge={
        pq ? (
          <Group gap={4} wrap="nowrap">
            <Badge size="xs" color="indigo" variant="light">
              {pq.codec}
            </Badge>
            <Badge size="xs" color="gray" variant="light" className="sdg-num">
              {pq.totalRows.toLocaleString()} rows · {pq.rowGroupCount} row{' '}
              {pq.rowGroupCount === 1 ? 'group' : 'groups'}
            </Badge>
          </Group>
        ) : shownFile?.truncated ? (
          <Badge size="xs" color="gray" variant="light">
            {shownFile.serverTruncated && shownFile.totalBytes
              ? `Preview · first 64 KB of ${formatBytes(shownFile.totalBytes)}`
              : shownFile.totalBytes
                ? `First ${shownFile.shownLines ?? 250} lines · ${formatBytes(shownFile.totalBytes)}`
                : `First ${shownFile.shownLines ?? 250} lines`}
          </Badge>
        ) : null
      }
      headerActions={
        shownFile ? (
          <CopyButton value={copyPayload}>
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
      {shownFile &&
        (pq ? (
          <Stack gap="sm" style={{ flex: 1, minHeight: 0 }}>
            {pq.totalRows > pq.rows.length && (
              <Text size="xs" c="dimmed" className="sdg-num">
                Showing first {pq.rows.length.toLocaleString()} of {pq.totalRows.toLocaleString()} rows.
              </Text>
            )}
            {pq.schema.length > 0 && (
              <Group gap={6} wrap="wrap" aria-label="Parquet logical schema">
                <Text size="11px" fw={700} tt="uppercase" c="dimmed">
                  Schema ({pq.schema.length}):
                </Text>
                {pq.schema.map((col) => (
                  <Badge key={col.name} size="xs" variant="outline" color="gray" tt="none" ff="monospace">
                    {col.name}: {col.type}
                    {col.nullable ? '?' : ''}
                  </Badge>
                ))}
              </Group>
            )}
            <PreviewDataTable
              ariaLabel={`Parquet preview for ${shownFile.path}`}
              columns={pqColumns}
              rows={pq.rows}
              maxHeight={440}
              showCopyActions
              emptyMessage="Parquet file contains 0 rows."
            />
          </Stack>
        ) : (
          <Code block className="sdg-code-editor" style={{ flex: 1, minHeight: 0, overflow: 'auto' }}>
            {shownFile.content}
          </Code>
        ))}
    </StudioDrawer>
  );
}
