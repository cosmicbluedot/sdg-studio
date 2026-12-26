import { Alert, Badge, Code, Group, Paper, Progress, SimpleGrid, Stack, Table, Text, ThemeIcon } from '@mantine/core';
import { CheckCircle2, Clock, Gauge, Layers, ShieldCheck, XCircle } from 'lucide-react';
import { useVirtualRows } from '../../hooks/useVirtualRows';
import { formatDurationSeconds, type RunStatusResponse } from '../../types';
import { withStableKeys } from '../../utils/listKeys';
import { BulkLoadReportCard } from '../BulkLoadReportCard';
import { ChaosManifestCard } from './ChaosManifestCard';
import { RunQualityCopyMaskSection } from './RunQualityCopyMaskSection';
import { RunQualityFidelitySection } from './RunQualityFidelitySection';

export interface RunQualityReportProps {
  run: RunStatusResponse;
  onOpenColumnInspector?: (table: string, column: string) => void;
}

export function RunQualityReport({ run, onOpenColumnInspector }: RunQualityReportProps) {
  const tables = run.qualityReport?.tables ?? [];
  const { containerRef, virtualItems, topSpacerHeight, bottomSpacerHeight, isVirtualized, onScroll } = useVirtualRows<
    NonNullable<RunStatusResponse['qualityReport']>['tables'][number],
    HTMLElement
  >({
    items: tables,
    itemHeight: 36,
    containerHeight: 420,
    overscan: 6,
    threshold: 60,
  });

  if (run.qualityReport) {
    const qr = run.qualityReport;
    const chaosManifest = run.chaosManifest ?? qr.chaosManifest ?? null;
    const hasLiveCounts = Boolean(run.postLoadCounts && Object.keys(run.postLoadCounts).length > 0);
    const colSpan = hasLiveCounts ? 6 : 5;

    return (
      <Stack gap="md">
        <SimpleGrid cols={{ base: 2, sm: 4 }} spacing="sm">
          <Paper withBorder p="sm" radius="md">
            <Group gap="xs" mb={4}>
              <ThemeIcon size="sm" variant="light" color="indigo">
                <Layers size={13} />
              </ThemeIcon>
              <Text size="xs" c="dimmed">
                Total Rows
              </Text>
            </Group>
            <Text fw={700} size="lg">
              {qr.totalRowsGenerated.toLocaleString()}
            </Text>
          </Paper>

          <Paper withBorder p="sm" radius="md">
            <Group gap="xs" mb={4}>
              <ThemeIcon size="sm" variant="light" color="indigo">
                <Clock size={13} />
              </ThemeIcon>
              <Text size="xs" c="dimmed">
                Duration
              </Text>
            </Group>
            <Text fw={700} size="lg">
              {formatDurationSeconds(qr.durationMs)}
            </Text>
            <Text size="xs" c="dimmed">
              {qr.durationMs.toLocaleString()} ms
            </Text>
          </Paper>

          <Paper withBorder p="sm" radius="md">
            <Group gap="xs" mb={4}>
              <ThemeIcon size="sm" variant="light" color="gray">
                <Gauge size={13} />
              </ThemeIcon>
              <Text size="xs" c="dimmed">
                Throughput
              </Text>
            </Group>
            <Text fw={700} size="md" style={{ whiteSpace: 'nowrap' }}>
              {Math.round(qr.rowsPerSecond).toLocaleString()} rows/s
            </Text>
            <Text size="xs" c="dimmed">
              rows generated / sec
            </Text>
          </Paper>

          <Paper withBorder p="sm" radius="md">
            <Group gap="xs" mb={4}>
              <ThemeIcon size="sm" variant="light" color={qr.allForeignKeysVerified ? 'teal' : 'red'}>
                {qr.allForeignKeysVerified ? (
                  <ShieldCheck size={13} aria-hidden="true" />
                ) : (
                  <XCircle size={13} aria-hidden="true" />
                )}
              </ThemeIcon>
              <Text size="xs" c="dimmed">
                FK Integrity
              </Text>
            </Group>
            <Text fw={700} size="lg" c={qr.allForeignKeysVerified ? 'teal' : 'red'}>
              {qr.allForeignKeysVerified ? '100% Pass' : 'Failed'}
            </Text>
          </Paper>
        </SimpleGrid>

        {(qr.assertions?.length ?? 0) > 0 && (
          <Stack gap={6}>
            <Group justify="space-between">
              <Text size="xs" fw={700} tt="uppercase" c="dimmed">
                Quality-Gate Assertions
              </Text>
              <Badge size="xs" color={qr.allAssertionsPassed ? 'teal' : 'red'} variant="filled">
                {qr.allAssertionsPassed ? 'ALL PASS' : 'FAILED'}
              </Badge>
            </Group>
            {withStableKeys(qr.assertions!, (ar) => `${ar.table}|${ar.name}|${ar.details ?? ''}`).map(
              ({ item: ar, key }) => (
                <Group
                  key={key}
                  justify="space-between"
                  px="xs"
                  py={5}
                  style={{
                    border: `1px solid var(--mantine-color-${ar.passed ? 'teal' : 'red'}-3)`,
                    borderRadius: 6,
                  }}
                >
                  <Group gap="xs">
                    <Badge size="xs" color={ar.passed ? 'teal' : 'red'} variant="light">
                      {ar.passed ? 'PASS' : 'FAIL'}
                    </Badge>
                    <Text size="xs" fw={600}>
                      {ar.name}
                    </Text>
                    <Text size="xs" ff="monospace" c="dimmed">
                      ({ar.table})
                    </Text>
                  </Group>
                  <Text size="xs" c={ar.passed ? 'dimmed' : 'red'}>
                    {ar.details}
                  </Text>
                </Group>
              )
            )}
          </Stack>
        )}

        {qr.statisticalFidelity && (
          <RunQualityFidelitySection
            runId={run.runId}
            fidelity={qr.statisticalFidelity}
            allForeignKeysVerified={qr.allForeignKeysVerified}
            assertions={qr.assertions}
            onOpenColumnInspector={onOpenColumnInspector}
          />
        )}

        <BulkLoadReportCard report={run.bulkLoadReport} />

        {chaosManifest && <ChaosManifestCard manifest={chaosManifest} />}

        {hasLiveCounts && run.postLoadCounts && (
          <Alert color="teal" variant="light" py={8} icon={<CheckCircle2 size={16} />}>
            <Text size="xs" fw={600}>
              Post-Load DB Verification passed — queried live <Code>SELECT COUNT(*)</Code> across{' '}
              {Object.keys(run.postLoadCounts).length} target table
              {Object.keys(run.postLoadCounts).length === 1 ? '' : 's'}.
            </Text>
          </Alert>
        )}

        <section
          ref={containerRef}
          onScroll={onScroll}
          // biome-ignore lint/a11y/noNoninteractiveTabindex: Keyboard-scrollable overflow data region (WCAG 2.1.1)
          tabIndex={0}
          aria-label="Generated rows by table"
          className="sdg-table-region"
          style={{ maxHeight: 420, overflow: 'auto' }}
        >
          <Table striped withTableBorder fz="xs">
            <Table.Thead style={{ position: 'sticky', top: 0, zIndex: 1, background: 'var(--sdg-surface-bg)' }}>
              <Table.Tr>
                <Table.Th>Table</Table.Th>
                <Table.Th>Status</Table.Th>
                <Table.Th ta="right">Generated</Table.Th>
                {hasLiveCounts && <Table.Th ta="right">Live DB Count</Table.Th>}
                <Table.Th w={140}>Volume Share</Table.Th>
                <Table.Th>Scenarios</Table.Th>
              </Table.Tr>
            </Table.Thead>
            <Table.Tbody>
              {isVirtualized && topSpacerHeight > 0 && (
                <Table.Tr aria-hidden="true" role="presentation">
                  <Table.Td
                    colSpan={colSpan}
                    style={{ height: topSpacerHeight, padding: 0, border: 0, lineHeight: 0 }}
                  />
                </Table.Tr>
              )}
              {virtualItems.map(({ item: t }) => {
                const total = Math.max(1, qr.totalRowsGenerated);
                const pct = Math.round((t.rowsGenerated / total) * 100);
                const liveCount = run.postLoadCounts?.[t.table];
                return (
                  <Table.Tr key={t.table}>
                    <Table.Td ff="monospace" fw={500}>
                      {t.table}
                    </Table.Td>
                    <Table.Td>
                      <Badge size="xs" variant="light" color={t.mode === 'SKIP' ? 'gray' : 'indigo'}>
                        {t.mode === 'GENERATE'
                          ? 'Generated'
                          : t.mode === 'SKIP'
                            ? 'Skipped'
                            : t.mode === 'SEED_FILE'
                              ? 'CSV Seed'
                              : 'Live DB'}
                      </Badge>
                    </Table.Td>
                    <Table.Td ta="right" fw={600}>
                      {t.rowsGenerated.toLocaleString()}
                    </Table.Td>
                    {hasLiveCounts && (
                      <Table.Td ta="right">
                        {liveCount !== undefined ? (
                          <Badge size="xs" color="teal" variant="light">
                            {liveCount.toLocaleString()}
                          </Badge>
                        ) : (
                          <Text size="xs" c="dimmed">
                            —
                          </Text>
                        )}
                      </Table.Td>
                    )}
                    <Table.Td>
                      <Group gap={6} wrap="nowrap">
                        <Progress
                          value={pct}
                          size="sm"
                          color="indigo"
                          aria-label={`Row share for ${t.table}: ${pct}%`}
                          style={{ flex: 1 }}
                        />
                        <Text size="xs" c="dimmed" w={32} ta="right">
                          {pct}%
                        </Text>
                      </Group>
                    </Table.Td>
                    <Table.Td>
                      {Object.keys(t.scenarioCounts ?? {}).length === 0
                        ? '—'
                        : Object.entries(t.scenarioCounts).map(([k, v]) => (
                            <Badge key={k} size="xs" variant="outline" mr={4}>
                              {k}: {v}
                            </Badge>
                          ))}
                    </Table.Td>
                  </Table.Tr>
                );
              })}
              {isVirtualized && bottomSpacerHeight > 0 && (
                <Table.Tr aria-hidden="true" role="presentation">
                  <Table.Td
                    colSpan={colSpan}
                    style={{ height: bottomSpacerHeight, padding: 0, border: 0, lineHeight: 0 }}
                  />
                </Table.Tr>
              )}
            </Table.Tbody>
          </Table>
        </section>
      </Stack>
    );
  }

  if (run.copyMaskAudit) {
    return (
      <RunQualityCopyMaskSection
        audit={run.copyMaskAudit}
        postLoadCounts={run.postLoadCounts}
        fallbackBulkLoadReport={run.bulkLoadReport}
      />
    );
  }

  return (
    <Text size="sm" c="dimmed">
      Quality report will appear once generation completes.
    </Text>
  );
}
