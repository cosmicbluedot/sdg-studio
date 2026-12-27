import { Badge, Button, Collapse, Group, Paper, Stack, Table, Text, UnstyledButton } from '@mantine/core';
import { ChevronDown, ChevronRight } from 'lucide-react';
import { Fragment, useEffect, useState } from 'react';
import type { AssertionResult, RunStatusResponse } from '../../types';
import { withStableKeys } from '../../utils/listKeys';
import { CorrelationHeatmapCanvas } from '../charts/CorrelationHeatmapCanvas';
import { RuleExamplePopover } from '../RuleExamplePopover';
import { FidelityHistogramPanel } from './FidelityHistogramPanel';
import { TrustSummaryStrip } from './TrustSummaryStrip';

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
  allForeignKeysVerified?: boolean;
  assertions?: AssertionResult[];
  onOpenColumnInspector?: (table: string, column: string) => void;
}

function MatchTh() {
  return (
    <Table.Th miw={74} style={{ whiteSpace: 'nowrap' }}>
      Match
    </Table.Th>
  );
}

function ExpandableColumnTrigger({
  label,
  expanded,
  onToggle,
}: {
  label: string;
  expanded: boolean;
  onToggle: () => void;
}) {
  return (
    <UnstyledButton
      type="button"
      aria-expanded={expanded}
      onClick={onToggle}
      style={{ display: 'inline-flex', alignItems: 'center', gap: 4, font: 'inherit' }}
    >
      {expanded ? <ChevronDown size={12} aria-hidden="true" /> : <ChevronRight size={12} aria-hidden="true" />}
      <span>{label}</span>
    </UnstyledButton>
  );
}

function MatchCell({ status, scorePct, count }: { status: string; scorePct?: number | null; count: number }) {
  const color = status === 'PASS' ? 'teal' : status === 'DRIFT' ? 'orange' : status === 'INFO' ? 'indigo' : 'gray';
  const label = status === 'INFO' ? 'Info' : status === 'LOW_SAMPLE' ? `n=${count}` : `${(scorePct ?? 0).toFixed(1)}%`;
  return (
    <Table.Td style={{ whiteSpace: 'nowrap' }}>
      <Badge size="xs" variant="light" color={color} styles={{ label: { overflow: 'visible' } }}>
        {label}
      </Badge>
    </Table.Td>
  );
}

export function RunQualityFidelitySection({
  runId,
  fidelity: sf,
  allForeignKeysVerified,
  assertions,
  onOpenColumnInspector,
}: RunQualityFidelitySectionProps) {
  const [showDiagnostics, setShowDiagnostics] = useState(false);
  const [expandedKey, setExpandedKey] = useState<string | null>(null);

  useEffect(() => {
    if (runId) {
      setShowDiagnostics(false);
      setExpandedKey(null);
    }
  }, [runId]);

  const cats = sf.categoricals ?? [];
  const seas = sf.seasonals ?? [];
  const rules = sf.rules ?? [];
  const multivariate = sf.multivariateFidelity ?? [];
  const hasLowSample = [sf.columnCurves, sf.correlations, cats, seas, rules, multivariate].some((arr) =>
    arr.some((x) => x.status === 'LOW_SAMPLE')
  );
  const totalMetrics =
    sf.columnCurves.length + sf.correlations.length + cats.length + seas.length + rules.length + multivariate.length;

  if (totalMetrics === 0 && sf.diagnostics.length === 0) return null;

  const summaryColor =
    sf.overallScorePct == null
      ? hasLowSample
        ? 'gray'
        : rules.length > 0
          ? 'indigo'
          : 'orange'
      : sf.overallScorePct >= 90
        ? 'teal'
        : 'orange';
  const summaryLabel =
    sf.overallScorePct != null
      ? `${sf.overallScorePct.toFixed(1)}% Match`
      : hasLowSample
        ? 'Low Sample'
        : rules.length > 0
          ? 'Rule Summary'
          : 'Diagnostics';

  return (
    <Stack gap={6}>
      <Group justify="space-between" align="center">
        <Group gap={6}>
          <Text size="xs" fw={700} tt="uppercase" c="dimmed">
            Statistical Fidelity
          </Text>
          <RuleExamplePopover ruleId="statistical-fidelity" />
        </Group>
        <Badge size="xs" variant="filled" color={summaryColor}>
          {summaryLabel}
        </Badge>
      </Group>
      <Text size="11px" c="dimmed">
        Measures how closely generated rows match curves, linked correlations, and business rules. Strict 0-violation
        invariant checks appear under Quality-Gate Assertions above.
      </Text>

      <TrustSummaryStrip
        runId={runId}
        overallScorePct={sf.overallScorePct}
        allForeignKeysVerified={allForeignKeysVerified}
        assertions={assertions}
      />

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
              <MatchTh />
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
                  <MatchCell status={rf.status} scorePct={rf.fidelityScorePct} count={rf.sampleCount} />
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
              <MatchTh />
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {withStableKeys(sf.columnCurves, (cf) => `${cf.table}.${cf.column}|${cf.distribution}`).map(
              ({ item: cf, key }) => {
                const rowId = `curve:${key}`;
                const isExpanded = expandedKey === rowId;
                return (
                  <Fragment key={key}>
                    <Table.Tr>
                      <Table.Td ff="monospace">
                        <ExpandableColumnTrigger
                          label={`${cf.table}.${cf.column}`}
                          expanded={isExpanded}
                          onToggle={() => setExpandedKey(isExpanded ? null : rowId)}
                        />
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
                      <MatchCell status={cf.status} scorePct={cf.fidelityScorePct} count={cf.sampleCount} />
                    </Table.Tr>
                    {isExpanded && (
                      <Table.Tr>
                        <Table.Td colSpan={5}>
                          <FidelityHistogramPanel curve={cf} onOpenColumnInspector={onOpenColumnInspector} />
                        </Table.Td>
                      </Table.Tr>
                    )}
                  </Fragment>
                );
              }
            )}
          </Table.Tbody>
        </Table>
      )}

      {sf.correlations.length > 0 && (
        <Stack gap="xs">
          <CorrelationHeatmapCanvas correlations={sf.correlations} />
          <Table striped withTableBorder fz="xs">
            <Table.Thead>
              <Table.Tr>
                <Table.Th>Linked Pair</Table.Th>
                <Table.Th>Target r</Table.Th>
                <Table.Th>Actual r</Table.Th>
                <MatchTh />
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
                    <MatchCell status={cr.status} scorePct={cr.fidelityScorePct} count={cr.pairCount} />
                  </Table.Tr>
                )
              )}
            </Table.Tbody>
          </Table>
        </Stack>
      )}

      {multivariate.length > 0 && (
        <Table striped withTableBorder fz="xs" aria-label="Sliced Wasserstein multivariate fidelity">
          <Table.Thead>
            <Table.Tr>
              <Table.Th scope="col">Multivariate Joint (SW₂)</Table.Th>
              <Table.Th scope="col">Columns</Table.Th>
              <Table.Th scope="col">SW₂ Distance</Table.Th>
              <Table.Th scope="col">Sample / Ref</Table.Th>
              <MatchTh />
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {withStableKeys(multivariate, (sw) => `${sw.table}|${sw.columns.join(',')}`).map(({ item: sw, key }) => {
              const isSkipped = sw.status === 'SKIPPED';
              const badgeColor = sw.status === 'PASS' ? 'teal' : sw.status === 'DRIFT' ? 'orange' : 'gray';
              return (
                <Table.Tr key={key}>
                  <Table.Td ff="monospace" fw={600}>
                    {sw.table}
                  </Table.Td>
                  <Table.Td>
                    {isSkipped ? (
                      <Text size="xs" c="dimmed">
                        &lt; 2 numeric columns; skipped SW₂
                      </Text>
                    ) : (
                      <Text size="xs" ff="monospace">
                        {sw.columns.join(', ')} ({sw.projectionCount} proj)
                      </Text>
                    )}
                  </Table.Td>
                  <Table.Td ff="monospace" fw={600}>
                    {isSkipped ? '—' : sw.sw2Distance.toFixed(4)}
                  </Table.Td>
                  <Table.Td className="sdg-num">
                    {sw.sampleCount.toLocaleString()} / {sw.referenceCount.toLocaleString()}
                  </Table.Td>
                  <Table.Td style={{ whiteSpace: 'nowrap' }}>
                    <Badge size="xs" variant="light" color={badgeColor}>
                      {isSkipped
                        ? 'Skipped'
                        : sw.status === 'LOW_SAMPLE'
                          ? `n=${sw.sampleCount}`
                          : `${sw.fidelityScorePct.toFixed(1)}%`}
                    </Badge>
                  </Table.Td>
                </Table.Tr>
              );
            })}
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
              <MatchTh />
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {withStableKeys(cats, (ct) => `${ct.table}.${ct.column}`).map(({ item: ct, key }) => {
              const rowId = `cat:${key}`;
              const isExpanded = expandedKey === rowId;
              return (
                <Fragment key={key}>
                  <Table.Tr>
                    <Table.Td ff="monospace">
                      <ExpandableColumnTrigger
                        label={`${ct.table}.${ct.column}`}
                        expanded={isExpanded}
                        onToggle={() => setExpandedKey(isExpanded ? null : rowId)}
                      />
                    </Table.Td>
                    <Table.Td>{ct.topExpected}</Table.Td>
                    <Table.Td fw={600}>{ct.topObserved}</Table.Td>
                    <Table.Td>{ct.totalVariationDistance.toFixed(3)}</Table.Td>
                    <MatchCell status={ct.status} scorePct={ct.fidelityScorePct} count={ct.sampleCount} />
                  </Table.Tr>
                  {isExpanded && (
                    <Table.Tr>
                      <Table.Td colSpan={5}>
                        <FidelityHistogramPanel categorical={ct} onOpenColumnInspector={onOpenColumnInspector} />
                      </Table.Td>
                    </Table.Tr>
                  )}
                </Fragment>
              );
            })}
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
              <MatchTh />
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
                <MatchCell status={sc.status} scorePct={sc.fidelityScorePct} count={sc.sampleCount} />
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
