import { useEffect, useState } from 'react';
import {
  Alert,
  Badge,
  Button,
  Code,
  Collapse,
  Group,
  Paper,
  Progress,
  SimpleGrid,
  Stack,
  Table,
  Text,
  ThemeIcon,
} from '@mantine/core';
import { CheckCircle2, ChevronDown, ChevronRight, Clock, Gauge, Layers, ShieldCheck } from 'lucide-react';
import { formatDurationSeconds, type RunStatusResponse } from '../../types';
import { withStableKeys } from '../../utils/listKeys';
import { BulkLoadReportCard } from '../BulkLoadReportCard';
import { RuleExamplePopover } from '../RuleExamplePopover';

const RULE_TYPE_META: Record<string, { label: string; color: string }> = {
  NULL_GROUP: { label: 'Blank Together', color: 'gray' },
  TIME_SERIES: { label: 'Time Drift', color: 'gray' },
  CAT_DEP: { label: 'Category CPT', color: 'gray' },
  CARDINALITY: { label: 'Count Curve', color: 'indigo' },
  DAY_LAG: { label: 'Date Lag', color: 'teal' },
  XOR_SPLIT: { label: 'Either / Or', color: 'orange' },
  COND_CARDINALITY: { label: 'Child Count', color: 'indigo' },
  LIFECYCLE: { label: 'Step History', color: 'teal' },
  STATE_MACHINE: { label: 'Branching Flow', color: 'gray' },
  SIBLING_SPLIT: { label: 'Exact Total', color: 'gray' },
};

export interface RunQualityReportProps {
  run: RunStatusResponse;
}

export function RunQualityReport({ run }: RunQualityReportProps) {
  const [showDiagnostics, setShowDiagnostics] = useState(false);

  useEffect(() => {
    if (run.runId) setShowDiagnostics(false);
  }, [run.runId]);

  if (run.qualityReport) {
    const qr = run.qualityReport;
    const sf = qr.statisticalFidelity;
    const cats = sf?.categoricals ?? [];
    const seas = sf?.seasonals ?? [];
    const rules = sf?.rules ?? [];
    const hasLowSample = sf
      ? sf.columnCurves.some((c) => c.status === 'LOW_SAMPLE') ||
        sf.correlations.some((c) => c.status === 'LOW_SAMPLE') ||
        cats.some((c) => c.status === 'LOW_SAMPLE') ||
        seas.some((c) => c.status === 'LOW_SAMPLE') ||
        rules.some((r) => r.status === 'LOW_SAMPLE')
      : false;
    const totalMetrics = sf
      ? sf.columnCurves.length + sf.correlations.length + cats.length + seas.length + rules.length
      : 0;
    const hasLiveCounts = Boolean(run.postLoadCounts && Object.keys(run.postLoadCounts).length > 0);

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
              <ThemeIcon size="sm" variant="light" color="teal">
                <ShieldCheck size={13} />
              </ThemeIcon>
              <Text size="xs" c="dimmed">
                FK Integrity
              </Text>
            </Group>
            <Text fw={700} size="lg" c="teal">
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

        {sf && (totalMetrics > 0 || sf.diagnostics.length > 0) && (
          <Stack gap={6}>
            <Group justify="space-between" align="center">
              <Group gap={6}>
                <Text size="xs" fw={700} tt="uppercase" c="dimmed">
                  Statistical Fidelity
                </Text>
                <RuleExamplePopover ruleId="statistical-fidelity" />
              </Group>
              <Badge
                size="xs"
                variant="filled"
                color={
                  sf.overallScorePct == null
                    ? hasLowSample
                      ? 'gray'
                      : rules.length > 0
                        ? 'indigo'
                        : 'orange'
                    : sf.overallScorePct >= 90
                      ? 'teal'
                      : sf.overallScorePct >= 75
                        ? 'orange'
                        : 'orange'
                }
              >
                {sf.overallScorePct != null
                  ? `${sf.overallScorePct.toFixed(1)}% Match`
                  : hasLowSample
                    ? 'Low Sample'
                    : rules.length > 0
                      ? 'Rule Summary'
                      : 'Diagnostics'}
              </Badge>
            </Group>
            <Text size="11px" c="dimmed">
              Measures how closely generated rows match curves, linked correlations, and business rules. Strict
              0-violation invariant checks appear under Quality-Gate Assertions above.
            </Text>

            {rules.length > 0 && (
              <Table striped withTableBorder fz="xs">
                <Table.Thead>
                  <Table.Tr>
                    <Table.Th>Business Rule</Table.Th>
                    <Table.Th miw={104} style={{ whiteSpace: 'nowrap' }}>
                      Type
                    </Table.Th>
                    <Table.Th>Target</Table.Th>
                    <Table.Th>Actual</Table.Th>
                    <Table.Th miw={74} style={{ whiteSpace: 'nowrap' }}>
                      Match
                    </Table.Th>
                  </Table.Tr>
                </Table.Thead>
                <Table.Tbody>
                  {withStableKeys(rules, (rf) => `${rf.table}|${rf.ruleType}|${rf.ruleName}`).map(
                    ({ item: rf, key }) => {
                      const meta = RULE_TYPE_META[rf.ruleType] ?? { label: rf.ruleType, color: 'gray' };
                      return (
                        <Table.Tr key={key}>
                          <Table.Td>
                            <Text size="xs" fw={600}>
                              {rf.ruleName}
                            </Text>
                            <Text size="10px" ff="monospace" c="dimmed">
                              {rf.table}
                            </Text>
                          </Table.Td>
                          <Table.Td style={{ whiteSpace: 'nowrap' }}>
                            <Badge
                              size="xs"
                              variant="light"
                              color={meta.color}
                              styles={{ label: { overflow: 'visible' } }}
                            >
                              {meta.label}
                            </Badge>
                          </Table.Td>
                          <Table.Td>{rf.targetSummary}</Table.Td>
                          <Table.Td fw={500}>{rf.observedSummary}</Table.Td>
                          <Table.Td style={{ whiteSpace: 'nowrap' }}>
                            <Badge
                              size="xs"
                              variant="light"
                              styles={{ label: { overflow: 'visible' } }}
                              color={
                                rf.status === 'PASS'
                                  ? 'teal'
                                  : rf.status === 'DRIFT'
                                    ? 'orange'
                                    : rf.status === 'INFO'
                                      ? 'indigo'
                                      : 'gray'
                              }
                            >
                              {rf.status === 'INFO'
                                ? 'Info'
                                : rf.status === 'LOW_SAMPLE'
                                  ? `n=${rf.sampleCount}`
                                  : `${(rf.fidelityScorePct ?? 0).toFixed(1)}%`}
                            </Badge>
                          </Table.Td>
                        </Table.Tr>
                      );
                    }
                  )}
                </Table.Tbody>
              </Table>
            )}

            {sf.columnCurves.length > 0 && (
              <Table striped withTableBorder fz="xs">
                <Table.Thead>
                  <Table.Tr>
                    <Table.Th>Column</Table.Th>
                    <Table.Th>Curve</Table.Th>
                    <Table.Th>Median (Target / Actual)</Table.Th>
                    <Table.Th>P10–P90 (Actual)</Table.Th>
                    <Table.Th miw={74} style={{ whiteSpace: 'nowrap' }}>
                      Match
                    </Table.Th>
                  </Table.Tr>
                </Table.Thead>
                <Table.Tbody>
                  {withStableKeys(sf.columnCurves, (cf) => `${cf.table}.${cf.column}|${cf.distribution}`).map(
                    ({ item: cf, key }) => (
                      <Table.Tr key={key}>
                        <Table.Td ff="monospace">
                          {cf.table}.{cf.column}
                        </Table.Td>
                        <Table.Td>{cf.distribution}</Table.Td>
                        <Table.Td>
                          {cf.targetMedian} /{' '}
                          <Text span fw={600}>
                            {cf.observedMedian}
                          </Text>
                        </Table.Td>
                        <Table.Td>
                          {cf.observedP10} – {cf.observedP90}
                        </Table.Td>
                        <Table.Td style={{ whiteSpace: 'nowrap' }}>
                          <Badge
                            size="xs"
                            variant="light"
                            styles={{ label: { overflow: 'visible' } }}
                            color={cf.status === 'PASS' ? 'teal' : cf.status === 'LOW_SAMPLE' ? 'gray' : 'orange'}
                          >
                            {cf.status === 'LOW_SAMPLE' ? `n=${cf.sampleCount}` : `${cf.fidelityScorePct.toFixed(1)}%`}
                          </Badge>
                        </Table.Td>
                      </Table.Tr>
                    )
                  )}
                </Table.Tbody>
              </Table>
            )}

            {sf.correlations.length > 0 && (
              <Table striped withTableBorder fz="xs">
                <Table.Thead>
                  <Table.Tr>
                    <Table.Th>Linked Pair</Table.Th>
                    <Table.Th>Target r</Table.Th>
                    <Table.Th>Actual r</Table.Th>
                    <Table.Th miw={74} style={{ whiteSpace: 'nowrap' }}>
                      Match
                    </Table.Th>
                  </Table.Tr>
                </Table.Thead>
                <Table.Tbody>
                  {withStableKeys(sf.correlations, (cr) => `${cr.table}|${cr.columnA}|${cr.columnB}`).map(
                    ({ item: cr, key }) => (
                      <Table.Tr key={key}>
                        <Table.Td>
                          <Text size="xs" ff="monospace">
                            {cr.table}: {cr.columnA} ↔ {cr.columnB}
                          </Text>
                          {cr.tailDegreesOfFreedom != null && (
                            <Group gap={4} mt={2}>
                              <Badge size="xs" variant="light" color="gray">
                                Student-t df={cr.tailDegreesOfFreedom}
                              </Badge>
                              {cr.observedJointTailPct != null && (
                                <Text size="10px" c="dimmed">
                                  top-10% joint: {cr.observedJointTailPct.toFixed(1)}%
                                </Text>
                              )}
                            </Group>
                          )}
                        </Table.Td>
                        <Table.Td>{cr.targetR.toFixed(2)}</Table.Td>
                        <Table.Td fw={600}>{cr.observedR.toFixed(2)}</Table.Td>
                        <Table.Td style={{ whiteSpace: 'nowrap' }}>
                          <Badge
                            size="xs"
                            variant="light"
                            styles={{ label: { overflow: 'visible' } }}
                            color={cr.status === 'PASS' ? 'teal' : cr.status === 'LOW_SAMPLE' ? 'gray' : 'orange'}
                          >
                            {cr.status === 'LOW_SAMPLE' ? `n=${cr.pairCount}` : `${cr.fidelityScorePct.toFixed(1)}%`}
                          </Badge>
                        </Table.Td>
                      </Table.Tr>
                    )
                  )}
                </Table.Tbody>
              </Table>
            )}

            {cats.length > 0 && (
              <Table striped withTableBorder fz="xs">
                <Table.Thead>
                  <Table.Tr>
                    <Table.Th>Categorical Column</Table.Th>
                    <Table.Th>Top Expected</Table.Th>
                    <Table.Th>Top Actual</Table.Th>
                    <Table.Th style={{ whiteSpace: 'nowrap' }}>TVD</Table.Th>
                    <Table.Th miw={74} style={{ whiteSpace: 'nowrap' }}>
                      Match
                    </Table.Th>
                  </Table.Tr>
                </Table.Thead>
                <Table.Tbody>
                  {withStableKeys(cats, (ct) => `${ct.table}.${ct.column}`).map(({ item: ct, key }) => (
                    <Table.Tr key={key}>
                      <Table.Td ff="monospace">
                        {ct.table}.{ct.column}
                      </Table.Td>
                      <Table.Td>{ct.topExpected}</Table.Td>
                      <Table.Td fw={600}>{ct.topObserved}</Table.Td>
                      <Table.Td>{ct.totalVariationDistance.toFixed(3)}</Table.Td>
                      <Table.Td style={{ whiteSpace: 'nowrap' }}>
                        <Badge
                          size="xs"
                          variant="light"
                          styles={{ label: { overflow: 'visible' } }}
                          color={ct.status === 'PASS' ? 'teal' : ct.status === 'LOW_SAMPLE' ? 'gray' : 'orange'}
                        >
                          {ct.status === 'LOW_SAMPLE' ? `n=${ct.sampleCount}` : `${ct.fidelityScorePct.toFixed(1)}%`}
                        </Badge>
                      </Table.Td>
                    </Table.Tr>
                  ))}
                </Table.Tbody>
              </Table>
            )}

            {seas.length > 0 && (
              <Table striped withTableBorder fz="xs">
                <Table.Thead>
                  <Table.Tr>
                    <Table.Th>Seasonal Date Column</Table.Th>
                    <Table.Th>Pattern</Table.Th>
                    <Table.Th style={{ whiteSpace: 'nowrap' }}>TVD</Table.Th>
                    <Table.Th miw={74} style={{ whiteSpace: 'nowrap' }}>
                      Match
                    </Table.Th>
                  </Table.Tr>
                </Table.Thead>
                <Table.Tbody>
                  {withStableKeys(seas, (sc) => `${sc.table}.${sc.column}|${sc.distribution}`).map(
                    ({ item: sc, key }) => (
                      <Table.Tr key={key}>
                        <Table.Td ff="monospace">
                          {sc.table}.{sc.column}
                        </Table.Td>
                        <Table.Td>{sc.distribution}</Table.Td>
                        <Table.Td>{sc.totalVariationDistance.toFixed(3)}</Table.Td>
                        <Table.Td style={{ whiteSpace: 'nowrap' }}>
                          <Badge
                            size="xs"
                            variant="light"
                            styles={{ label: { overflow: 'visible' } }}
                            color={sc.status === 'PASS' ? 'teal' : sc.status === 'LOW_SAMPLE' ? 'gray' : 'orange'}
                          >
                            {sc.status === 'LOW_SAMPLE' ? `n=${sc.sampleCount}` : `${sc.fidelityScorePct.toFixed(1)}%`}
                          </Badge>
                        </Table.Td>
                      </Table.Tr>
                    )
                  )}
                </Table.Tbody>
              </Table>
            )}

            {sf.diagnostics.length > 0 && (
              <Stack gap={4}>
                <Group justify="flex-start">
                  <Button
                    size="compact-xs"
                    variant="subtle"
                    color="orange"
                    leftSection={showDiagnostics ? <ChevronDown size={12} /> : <ChevronRight size={12} />}
                    onClick={() => setShowDiagnostics((prev) => !prev)}
                  >
                    Statistical Diagnostics ({sf.diagnostics.length})
                  </Button>
                </Group>
                <Collapse in={showDiagnostics}>
                  <Paper withBorder p="xs" radius="sm" style={{ background: 'var(--sdg-surface-subtle)' }}>
                    <Stack gap={4}>
                      {withStableKeys(sf.diagnostics, (d) => d).map(({ item: d, key }) => (
                        <Text key={key} size="xs" c="orange">
                          • {d}
                        </Text>
                      ))}
                    </Stack>
                  </Paper>
                </Collapse>
              </Stack>
            )}
          </Stack>
        )}

        <BulkLoadReportCard report={run.bulkLoadReport} />

        {hasLiveCounts && run.postLoadCounts && (
          <Alert color="teal" variant="light" py={8} icon={<CheckCircle2 size={16} />}>
            <Text size="xs" fw={600}>
              Post-Load DB Verification passed — queried live <Code>SELECT COUNT(*)</Code> across{' '}
              {Object.keys(run.postLoadCounts).length} target table
              {Object.keys(run.postLoadCounts).length === 1 ? '' : 's'}.
            </Text>
          </Alert>
        )}

        <Table striped withTableBorder fz="xs">
          <Table.Thead>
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
            {qr.tables.map((t) => {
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
          </Table.Tbody>
        </Table>
      </Stack>
    );
  }

  if (run.copyMaskAudit) {
    const audit = run.copyMaskAudit;
    const hasLiveCounts = Boolean(run.postLoadCounts && Object.keys(run.postLoadCounts).length > 0);
    return (
      <Stack gap="md">
        <SimpleGrid cols={{ base: 2, sm: 4 }} spacing="sm">
          <Paper withBorder p="sm" radius="md">
            <Text size="xs" c="dimmed">
              Rows Copied
            </Text>
            <Text fw={700} size="lg">
              {audit.totalRowsCopied.toLocaleString()}
            </Text>
          </Paper>
          <Paper withBorder p="sm" radius="md">
            <Text size="xs" c="dimmed">
              PII Masked
            </Text>
            <Text fw={700} size="lg" c="teal">
              {audit.totalValuesMasked.toLocaleString()}
            </Text>
          </Paper>
          <Paper withBorder p="sm" radius="md">
            <Text size="xs" c="dimmed">
              Duration
            </Text>
            <Text fw={700} size="lg">
              {formatDurationSeconds(audit.durationMs ?? 0)}
            </Text>
            <Text size="xs" c="dimmed">
              {(audit.durationMs ?? 0).toLocaleString()} ms
            </Text>
          </Paper>
          <Paper withBorder p="sm" radius="md">
            <Text size="xs" c="dimmed">
              Throughput
            </Text>
            <Text fw={700} size="md" c="indigo" style={{ whiteSpace: 'nowrap' }}>
              {Math.round(audit.rowsPerSecond ?? 0).toLocaleString()} rows/s
            </Text>
            <Text size="xs" c="dimmed" truncate>
              {audit.parallelismUsed ?? 1}x · {audit.fkMode}
            </Text>
          </Paper>
        </SimpleGrid>

        <Table striped withTableBorder fz="xs">
          <Table.Thead>
            <Table.Tr>
              <Table.Th>Table</Table.Th>
              <Table.Th ta="right">Rows Copied</Table.Th>
              {hasLiveCounts && <Table.Th ta="right">Live DB Count</Table.Th>}
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {Object.entries(audit.rowsByTable ?? {}).map(([tbl, cnt]) => (
              <Table.Tr key={tbl}>
                <Table.Td ff="monospace" fw={500}>
                  {tbl}
                </Table.Td>
                <Table.Td ta="right" fw={600}>
                  {cnt.toLocaleString()}
                </Table.Td>
                {hasLiveCounts && run.postLoadCounts && (
                  <Table.Td ta="right">
                    <Badge size="xs" color="teal" variant="light">
                      {(run.postLoadCounts[tbl] ?? 0).toLocaleString()}
                    </Badge>
                  </Table.Td>
                )}
              </Table.Tr>
            ))}
          </Table.Tbody>
        </Table>

        <BulkLoadReportCard report={audit.bulkLoadReport ?? run.bulkLoadReport} />

        {(audit.maskedColumns?.length ?? 0) > 0 && (
          <Group gap={6}>
            {audit.maskedColumns.map((mc) => (
              <Badge key={mc} size="xs" color="teal" variant="outline">
                {mc}
              </Badge>
            ))}
          </Group>
        )}
      </Stack>
    );
  }

  return (
    <Text size="sm" c="dimmed">
      Quality report will appear once generation completes.
    </Text>
  );
}
