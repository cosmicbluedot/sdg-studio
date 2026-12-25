import { Badge, Button, Collapse, Group, Paper, Stack, Table, Text } from '@mantine/core';
import { ChevronDown, ChevronRight } from 'lucide-react';
import { useEffect, useState } from 'react';
import type { RunStatusResponse } from '../../types';
import { withStableKeys } from '../../utils/listKeys';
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

type StatisticalFidelity = NonNullable<NonNullable<RunStatusResponse['qualityReport']>['statisticalFidelity']>;

interface RunQualityFidelitySectionProps {
  runId: string;
  fidelity: StatisticalFidelity;
}

export function RunQualityFidelitySection({ runId, fidelity: sf }: RunQualityFidelitySectionProps) {
  const [showDiagnostics, setShowDiagnostics] = useState(false);

  useEffect(() => {
    if (runId) setShowDiagnostics(false);
  }, [runId]);

  const cats = sf.categoricals ?? [];
  const seas = sf.seasonals ?? [];
  const rules = sf.rules ?? [];
  const hasLowSample =
    sf.columnCurves.some((c) => c.status === 'LOW_SAMPLE') ||
    sf.correlations.some((c) => c.status === 'LOW_SAMPLE') ||
    cats.some((c) => c.status === 'LOW_SAMPLE') ||
    seas.some((c) => c.status === 'LOW_SAMPLE') ||
    rules.some((r) => r.status === 'LOW_SAMPLE');
  const totalMetrics = sf.columnCurves.length + sf.correlations.length + cats.length + seas.length + rules.length;

  if (totalMetrics === 0 && sf.diagnostics.length === 0) {
    return null;
  }

  return (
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
        Measures how closely generated rows match curves, linked correlations, and business rules. Strict 0-violation
        invariant checks appear under Quality-Gate Assertions above.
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
            {withStableKeys(rules, (rf) => `${rf.table}|${rf.ruleType}|${rf.ruleName}`).map(({ item: rf, key }) => {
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
                    <Badge size="xs" variant="light" color={meta.color} styles={{ label: { overflow: 'visible' } }}>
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
            })}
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
            {withStableKeys(seas, (sc) => `${sc.table}.${sc.column}|${sc.distribution}`).map(({ item: sc, key }) => (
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
            ))}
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
  );
}
