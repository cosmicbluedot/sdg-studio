import { Alert, Button, Card, CopyButton, Group, Progress, Stack, Tabs, Text, ThemeIcon, Title } from '@mantine/core';
import { useReducedMotion } from '@mantine/hooks';
import { Check, Copy, FileSpreadsheet, Play, ShieldAlert } from 'lucide-react';
import { type RefObject, useEffect, useRef, useState } from 'react';
import { formatRunTitle, isCopyMaskRun, type RunStatusResponse } from '../../types';
import { RunApprovalBanner } from './RunApprovalBanner';
import { RunDownloadsPanel, RunHeaderActionButtons, RunRollbackPanel } from './RunArtifactsAndModals';
import { RunStatusBadge } from './RunHistoryList';
import { RunQualityReport } from './RunQualityReport';

const SPARKLINE_W = 120;
const SPARKLINE_H = 24;

export interface RunDetailInspectorCardProps {
  selectedRun: RunStatusResponse | null;
  runNumber: number;
  canRun: boolean;
  canApprove?: boolean;
  currentUserId?: string | null;
  currentUserEmail?: string | null;
  previewLoadingPath: string | null;
  rollingBack: boolean;
  throughputHistoryRef?: RefObject<Float64Array>;
  getThroughputSamples?: () => number[];
  throughputSamples?: readonly number[];
  onCancelRun: (runId: string) => void;
  onRunUpdated?: (updated: RunStatusResponse) => void;
  onInspectArtifact: (runId: string, path: string) => void;
  onOpenSqlWorkbench?: (runId: string, path: string) => void;
  onRollback: (run: RunStatusResponse) => void;
  onOpenColumnInspector?: (table: string, column: string) => void;
}

export function RunDetailInspectorCard({
  selectedRun,
  runNumber,
  canRun,
  canApprove,
  currentUserId,
  currentUserEmail,
  previewLoadingPath,
  rollingBack,
  throughputHistoryRef: _throughputHistoryRef,
  getThroughputSamples,
  throughputSamples,
  onCancelRun,
  onRunUpdated,
  onInspectArtifact,
  onOpenSqlWorkbench,
  onRollback,
  onOpenColumnInspector,
}: RunDetailInspectorCardProps) {
  const [activeTab, setActiveTab] = useState<string>('quality');
  const reduceMotion = useReducedMotion();
  const sparklineRef = useRef<HTMLCanvasElement | null>(null);

  useEffect(() => {
    if (activeTab === 'rollback' && !selectedRun?.hasManifest) {
      setActiveTab('quality');
    }
  }, [activeTab, selectedRun?.hasManifest]);

  const isRunning =
    selectedRun?.status === 'RUNNING' || selectedRun?.status === 'PENDING' || selectedRun?.status === 'CANCELLING';

  const activeSamples = throughputSamples ?? (isRunning && getThroughputSamples ? getThroughputSamples() : []);
  const latestRate = activeSamples.length > 0 ? activeSamples[activeSamples.length - 1] : null;
  const sampleKey = `${selectedRun?.runId ?? ''}:${selectedRun?.rowsEmitted ?? 0}:${activeSamples.length}`;

  useEffect(() => {
    const canvas = sparklineRef.current;
    if (!canvas || activeSamples.length === 0 || !sampleKey) return;
    let ctx: CanvasRenderingContext2D | null = null;
    try {
      ctx = canvas.getContext('2d');
    } catch {
      return;
    }
    if (!ctx) return;

    const dpr = typeof window !== 'undefined' ? Math.max(1, Math.min(3, window.devicePixelRatio || 1)) : 1;
    canvas.width = SPARKLINE_W * dpr;
    canvas.height = SPARKLINE_H * dpr;
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.clearRect(0, 0, SPARKLINE_W, SPARKLINE_H);

    const maxRate = Math.max(1, ...activeSamples);
    const padY = 3;
    const drawH = SPARKLINE_H - padY * 2;
    const stepX = activeSamples.length > 1 ? SPARKLINE_W / (activeSamples.length - 1) : SPARKLINE_W;

    ctx.strokeStyle = '#4c6ef5';
    ctx.lineWidth = 1.5;
    ctx.lineJoin = 'round';
    ctx.beginPath();
    for (let i = 0; i < activeSamples.length; i++) {
      const x = activeSamples.length === 1 ? SPARKLINE_W : i * stepX;
      const y = padY + drawH * (1 - Math.min(1, Math.max(0, activeSamples[i] / maxRate)));
      if (i === 0) ctx.moveTo(x, y);
      else ctx.lineTo(x, y);
    }
    ctx.stroke();

    if (!reduceMotion && activeSamples.length > 1) {
      ctx.lineTo(SPARKLINE_W, SPARKLINE_H);
      ctx.lineTo(0, SPARKLINE_H);
      ctx.closePath();
      ctx.fillStyle = 'rgba(76, 110, 245, 0.14)';
      ctx.fill();
    }
  }, [activeSamples, reduceMotion, sampleKey]);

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
                    <Button
                      size="compact-xs"
                      variant="outline"
                      color={copied ? 'teal' : 'gray'}
                      style={{
                        fontFamily: 'var(--mantine-font-family-monospace)',
                      }}
                      rightSection={
                        copied ? <Check size={10} aria-hidden="true" /> : <Copy size={10} aria-hidden="true" />
                      }
                      onClick={copy}
                    >
                      {copied ? 'Copied ID' : selectedRun.runId}
                    </Button>
                  )}
                </CopyButton>
              </Group>
            </div>

            <RunHeaderActionButtons run={selectedRun} />
          </Group>

          {isRunning &&
            (() => {
              const targetRows = selectedRun.estimatedTargetRows ?? 0;
              const hasTarget = targetRows > 0;
              const pct = hasTarget
                ? Math.min(100, Math.max(0, Math.round((selectedRun.rowsEmitted / targetRows) * 100)))
                : 100;
              const totalTables = selectedRun.totalTables ?? 0;
              const completedTables = selectedRun.completedTables ?? 0;
              return (
                <Stack gap={4}>
                  <Group justify="space-between" gap="xs" wrap="wrap">
                    <Group gap="xs" wrap="wrap">
                      <Text size="xs" fw={600} c="indigo">
                        {selectedRun.status === 'CANCELLING'
                          ? 'Cancelling run...'
                          : selectedRun.currentTable
                            ? `Generating ${selectedRun.currentTable}...`
                            : 'Generating dataset...'}
                      </Text>
                      {totalTables > 0 && (
                        <Text size="xs" c="dimmed" className="sdg-num">
                          Table {Math.min(completedTables, totalTables)} of {totalTables}
                        </Text>
                      )}
                    </Group>
                    <Group gap="xs" wrap="nowrap">
                      {activeSamples.length > 0 && (
                        <Group gap={6} wrap="nowrap">
                          <canvas
                            ref={sparklineRef}
                            width={SPARKLINE_W}
                            height={SPARKLINE_H}
                            aria-label={`Live throughput sparkline: ${Math.round(latestRate ?? 0).toLocaleString()} rows per second`}
                            style={{
                              width: SPARKLINE_W,
                              height: SPARKLINE_H,
                              display: 'block',
                              flexShrink: 0,
                              borderRadius: 4,
                              background: 'var(--sdg-surface-subtle)',
                            }}
                          />
                          {latestRate !== null && (
                            <Text size="xs" c="dimmed" className="sdg-num" style={{ whiteSpace: 'nowrap' }}>
                              {Math.round(latestRate).toLocaleString()} rows/s
                            </Text>
                          )}
                        </Group>
                      )}
                      <Text size="xs" c="dimmed" className="sdg-num">
                        {hasTarget
                          ? `${selectedRun.rowsEmitted.toLocaleString()} / ${targetRows.toLocaleString()} rows (${pct}%)`
                          : `${selectedRun.rowsEmitted.toLocaleString()} rows emitted`}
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
                  <Progress
                    value={pct}
                    animated={!reduceMotion}
                    striped
                    size="sm"
                    color="indigo"
                    aria-label={
                      hasTarget
                        ? `Generation progress: ${pct}% (${selectedRun.rowsEmitted.toLocaleString()} of ${targetRows.toLocaleString()} rows)`
                        : 'Generation run in progress'
                    }
                  />
                </Stack>
              );
            })()}

          <RunApprovalBanner
            run={selectedRun}
            currentUserId={currentUserId}
            currentUserEmail={currentUserEmail}
            canApprove={canApprove}
            onRunUpdated={onRunUpdated}
          />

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
              <RunQualityReport run={selectedRun} onOpenColumnInspector={onOpenColumnInspector} />
            </Tabs.Panel>

            <Tabs.Panel value="downloads">
              <RunDownloadsPanel
                run={selectedRun}
                previewLoadingPath={previewLoadingPath}
                onInspectArtifact={onInspectArtifact}
                onOpenSqlWorkbench={onOpenSqlWorkbench}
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
