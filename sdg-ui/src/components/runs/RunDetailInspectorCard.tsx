import {
  Alert,
  Badge,
  Button,
  Card,
  CopyButton,
  Group,
  Progress,
  Stack,
  Tabs,
  Text,
  ThemeIcon,
  Title,
} from '@mantine/core';
import { Check, Copy, FileSpreadsheet, Play, ShieldAlert } from 'lucide-react';
import { useEffect, useState } from 'react';
import { formatRunTitle, isCopyMaskRun, type RunStatusResponse } from '../../types';
import { RunDownloadsPanel, RunHeaderActionButtons, RunRollbackPanel } from './RunArtifactsAndModals';
import { RunStatusBadge } from './RunHistoryList';
import { RunQualityReport } from './RunQualityReport';

export interface RunDetailInspectorCardProps {
  selectedRun: RunStatusResponse | null;
  runNumber: number;
  canRun: boolean;
  previewLoadingPath: string | null;
  rollingBack: boolean;
  onCancelRun: (runId: string) => void;
  onInspectArtifact: (runId: string, path: string) => void;
  onRollback: (run: RunStatusResponse) => void;
}

export function RunDetailInspectorCard({
  selectedRun,
  runNumber,
  canRun,
  previewLoadingPath,
  rollingBack,
  onCancelRun,
  onInspectArtifact,
  onRollback,
}: RunDetailInspectorCardProps) {
  const [activeTab, setActiveTab] = useState<string>('quality');

  useEffect(() => {
    if (activeTab === 'rollback' && !selectedRun?.hasManifest) {
      setActiveTab('quality');
    }
  }, [activeTab, selectedRun?.hasManifest]);

  return (
    <Card withBorder shadow="xs" padding="md" h="100%">
      {!selectedRun ? (
        <Stack align="center" justify="center" mih={320} gap="xs">
          <FileSpreadsheet size={34} opacity={0.35} />
          <Text size="sm" c="dimmed">
            Select a run on the left to inspect its Quality Report, download files, or rollback.
          </Text>
        </Stack>
      ) : (
        <Stack gap="md">
          <Group justify="space-between" align="flex-start" wrap="nowrap" gap="sm">
            <div style={{ flex: 1, minWidth: 0 }}>
              <Group gap="xs" wrap="nowrap">
                <ThemeIcon size="sm" radius="sm" variant="light" color={isCopyMaskRun(selectedRun) ? 'teal' : 'indigo'}>
                  {isCopyMaskRun(selectedRun) ? <ShieldAlert size={13} /> : <Play size={13} />}
                </ThemeIcon>
                <Title order={5}>{formatRunTitle(selectedRun, runNumber)}</Title>
                <RunStatusBadge status={selectedRun.status} />
              </Group>
              <Group gap={6} mt={2} wrap="wrap">
                <Text size="xs" c="dimmed">
                  Started {new Date(selectedRun.startedAt).toLocaleString()}
                  {selectedRun.status === 'RUNNING' && selectedRun.currentTable
                    ? ` · Running ${selectedRun.currentTable}...`
                    : ''}
                </Text>
                <Text size="xs" c="dimmed">
                  ·
                </Text>
                <CopyButton value={selectedRun.runId}>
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
                      {copied ? 'Copied ID' : selectedRun.runId}
                    </Badge>
                  )}
                </CopyButton>
              </Group>
            </div>

            <RunHeaderActionButtons run={selectedRun} />
          </Group>

          {(selectedRun.status === 'RUNNING' ||
            selectedRun.status === 'PENDING' ||
            selectedRun.status === 'CANCELLING') && (
            <Stack gap={4}>
              <Group justify="space-between" gap="xs">
                <Text size="xs" fw={600} c="indigo">
                  {selectedRun.status === 'CANCELLING'
                    ? 'Cancelling run...'
                    : selectedRun.currentTable
                      ? `Generating ${selectedRun.currentTable}...`
                      : 'Generating dataset...'}
                </Text>
                <Group gap="xs">
                  <Text size="xs" c="dimmed" className="sdg-num">
                    {selectedRun.rowsEmitted.toLocaleString()} rows emitted
                  </Text>
                  {canRun && selectedRun.status !== 'CANCELLING' && (
                    <Button
                      size="compact-xs"
                      variant="default"
                      color="red"
                      onClick={() => onCancelRun(selectedRun.runId)}
                    >
                      Cancel
                    </Button>
                  )}
                </Group>
              </Group>
              <Progress value={100} animated striped size="sm" color="indigo" aria-label="Generation run in progress" />
            </Stack>
          )}

          {selectedRun.error && (
            <Alert color="red" title="Run Failed">
              {selectedRun.error}
            </Alert>
          )}

          <Tabs value={activeTab} onChange={(v) => setActiveTab(v ?? 'quality')}>
            <Tabs.List mb="md" className="sdg-tabs-strip">
              <Tabs.Tab value="quality">Quality Report</Tabs.Tab>
              <Tabs.Tab value="downloads">
                Downloads ({selectedRun.fileDetails?.length ?? selectedRun.exportedFiles.length})
              </Tabs.Tab>
              {selectedRun.hasManifest && <Tabs.Tab value="rollback">Rollback</Tabs.Tab>}
            </Tabs.List>

            <Tabs.Panel value="quality">
              <RunQualityReport run={selectedRun} />
            </Tabs.Panel>

            <Tabs.Panel value="downloads">
              <RunDownloadsPanel
                run={selectedRun}
                previewLoadingPath={previewLoadingPath}
                onInspectArtifact={onInspectArtifact}
              />
            </Tabs.Panel>

            {selectedRun.hasManifest && (
              <Tabs.Panel value="rollback">
                <RunRollbackPanel run={selectedRun} rollingBack={rollingBack} onRollback={onRollback} />
              </Tabs.Panel>
            )}
          </Tabs>
        </Stack>
      )}
    </Card>
  );
}
