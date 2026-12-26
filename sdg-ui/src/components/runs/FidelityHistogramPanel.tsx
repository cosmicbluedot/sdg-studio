import { Badge, Button, Group, Paper, Stack, Table, Text, UnstyledButton } from '@mantine/core';
import { ExternalLink, TableProperties } from 'lucide-react';
import { useId, useMemo, useState } from 'react';
import type { CategoricalFidelity, ColumnFidelity } from '../../types';

export interface FidelityHistogramPanelProps {
  curve?: ColumnFidelity;
  categorical?: CategoricalFidelity;
  onOpenColumnInspector?: (table: string, column: string) => void;
}

type MarkerId = 'p10' | 'median' | 'p90';

function fmtValue(v: number): string {
  const av = Math.abs(v);
  if (av >= 1_000_000) return `${(v / 1_000_000).toFixed(2)}M`;
  if (av >= 10_000) return `${(v / 1_000).toFixed(1)}k`;
  if (Math.abs(v - Math.round(v)) < 1e-4) return String(Math.round(v));
  return av >= 100 ? v.toFixed(1) : v.toFixed(2);
}

export function FidelityHistogramPanel({ curve, categorical, onOpenColumnInspector }: FidelityHistogramPanelProps) {
  const [showTable, setShowTable] = useState(false);
  const [activeMarker, setActiveMarker] = useState<MarkerId | null>(null);
  const titleId = useId();

  const width = 560;
  const height = 148;
  const padX = 14;
  const padTop = 14;
  const padBottom = 22;
  const plotW = width - padX * 2;
  const plotH = height - padTop - padBottom;

  const targetBins = curve?.targetBins ?? [];
  const observedBins = curve?.observedBins ?? [];
  const binCount = Math.max(targetBins.length, observedBins.length);
  const binMin = curve?.binMin ?? curve?.targetP10 ?? 0;
  const binMax = curve?.binMax ?? curve?.targetP90 ?? 1;

  const targetPath = useMemo(() => {
    if (!curve || targetBins.length === 0) return '';
    const slotW = plotW / targetBins.length;
    return targetBins
      .map((val, i) => {
        const x = padX + (i + 0.5) * slotW;
        const y = padTop + plotH * (1 - Math.min(1, Math.max(0, val)));
        return `${i === 0 ? 'M' : 'L'}${x.toFixed(1)},${y.toFixed(1)}`;
      })
      .join(' ');
  }, [curve, targetBins, plotW, plotH]);

  const markers = useMemo(() => {
    if (!curve || !Number.isFinite(binMin) || !Number.isFinite(binMax) || binMax <= binMin) {
      return [];
    }
    const toX = (val: number) => {
      const frac = Math.min(1, Math.max(0, (val - binMin) / (binMax - binMin)));
      return padX + frac * plotW;
    };
    return [
      {
        id: 'p10' as const,
        label: 'P10',
        x: toX(curve.observedP10),
        target: curve.targetP10,
        observed: curve.observedP10,
        color: 'var(--mantine-color-gray-6)',
      },
      {
        id: 'median' as const,
        label: 'Median',
        x: toX(curve.observedMedian),
        target: curve.targetMedian,
        observed: curve.observedMedian,
        color: 'var(--mantine-color-teal-6)',
      },
      {
        id: 'p90' as const,
        label: 'P90',
        x: toX(curve.observedP90),
        target: curve.targetP90,
        observed: curve.observedP90,
        color: 'var(--mantine-color-gray-6)',
      },
    ];
  }, [curve, binMin, binMax, plotW]);

  if (curve) {
    const activeMarkerObj = markers.find((m) => m.id === activeMarker) ?? null;
    const slotW = binCount > 0 ? plotW / binCount : plotW;
    const step = binCount > 0 ? (binMax - binMin) / binCount : 0;

    return (
      <Paper withBorder p="xs" radius="sm" bg="var(--sdg-surface-subtle)">
        <Stack gap="xs">
          <Group justify="space-between" align="center" wrap="wrap" gap="xs">
            <Group gap={6} wrap="wrap">
              <Text size="xs" fw={700} ff="monospace">
                {curve.table}.{curve.column}
              </Text>
              <Badge size="xs" variant="light" color="gray">
                {curve.distribution}
              </Badge>
              <Badge size="xs" variant="light" color={curve.status === 'PASS' ? 'teal' : 'orange'}>
                KS {curve.ksDistance.toFixed(3)}
              </Badge>
              <Badge size="xs" variant="outline" color="gray" className="sdg-num">
                n={curve.sampleCount.toLocaleString()}
              </Badge>
            </Group>
            <Group gap={6} wrap="nowrap">
              <Button
                size="compact-xs"
                variant="subtle"
                aria-expanded={showTable}
                leftSection={<TableProperties size={12} aria-hidden="true" />}
                onClick={() => setShowTable((prev) => !prev)}
              >
                {showTable ? 'Hide Data Table' : 'View Data Table'}
              </Button>
              <Button
                size="compact-xs"
                variant="light"
                color="indigo"
                leftSection={<ExternalLink size={12} aria-hidden="true" />}
                onClick={() => onOpenColumnInspector?.(curve.table, curve.column)}
              >
                Open Column Inspector
              </Button>
            </Group>
          </Group>

          {binCount > 0 ? (
            <svg
              viewBox={`0 0 ${width} ${height}`}
              width="100%"
              height={height}
              role="img"
              aria-labelledby={titleId}
              style={{ display: 'block', overflow: 'visible' }}
            >
              <title id={titleId}>
                {`32-bin Target vs Actual histogram for ${curve.table}.${curve.column} (${curve.distribution}), KS distance ${curve.ksDistance.toFixed(3)}`}
              </title>

              <line
                x1={padX}
                y1={padTop + plotH}
                x2={padX + plotW}
                y2={padTop + plotH}
                stroke="var(--mantine-color-gray-4)"
                strokeWidth={1}
              />

              {Array.from({ length: binCount }, (_, i) => {
                const obs = observedBins[i] ?? 0;
                const bh = Math.max(0, plotH * Math.min(1, Math.max(0, obs)));
                const bx = padX + i * slotW + 1;
                const bw = Math.max(2, slotW - 2);
                const lo = binMin + i * step;
                const hi = lo + step;
                return (
                  <rect
                    key={`bin-${lo.toFixed(6)}-${hi.toFixed(6)}`}
                    x={bx}
                    y={padTop + plotH - bh}
                    width={bw}
                    height={bh}
                    rx={1}
                    fill="var(--mantine-color-indigo-5)"
                    fillOpacity={0.58}
                  >
                    <title>
                      {`Bin ${i + 1} (${fmtValue(lo)}..${fmtValue(hi)}): observed ${(obs * 100).toFixed(1)}%, target ${((targetBins[i] ?? 0) * 100).toFixed(1)}%`}
                    </title>
                  </rect>
                );
              })}

              {targetPath && (
                <path
                  d={targetPath}
                  fill="none"
                  stroke="var(--mantine-color-teal-6)"
                  strokeWidth={2}
                  strokeLinejoin="round"
                />
              )}

              {markers.map((m) => {
                const isFocused = activeMarker === m.id;
                return (
                  <g key={m.id}>
                    <title>{`${m.label}: Target ${fmtValue(m.target)} · Actual ${fmtValue(m.observed)}`}</title>
                    <line
                      x1={m.x}
                      y1={padTop}
                      x2={m.x}
                      y2={padTop + plotH}
                      stroke={m.color}
                      strokeWidth={isFocused ? 2.5 : 1.5}
                      strokeDasharray={m.id === 'median' ? '3 2' : '2 2'}
                    />
                    <circle
                      cx={m.x}
                      cy={padTop + 4}
                      r={isFocused ? 5.5 : 4}
                      fill={m.color}
                      stroke="var(--sdg-surface-bg)"
                      strokeWidth={1.5}
                    />
                  </g>
                );
              })}

              <text x={padX} y={height - 4} fontSize="10" fill="var(--mantine-color-dimmed)">
                {fmtValue(binMin)}
              </text>
              <text x={padX + plotW} y={height - 4} fontSize="10" textAnchor="end" fill="var(--mantine-color-dimmed)">
                {fmtValue(binMax)}
              </text>
            </svg>
          ) : (
            <Text size="xs" c="dimmed">
              Bin histogram vectors were not recorded for this column.
            </Text>
          )}

          <Group justify="space-between" align="center" wrap="wrap" gap="xs">
            <Group gap="xs" wrap="wrap">
              {[
                { id: 'p10' as const, label: 'P10', obs: curve.observedP10, tgt: curve.targetP10, color: 'dimmed' },
                {
                  id: 'median' as const,
                  label: 'Median',
                  obs: curve.observedMedian,
                  tgt: curve.targetMedian,
                  color: 'teal',
                },
                { id: 'p90' as const, label: 'P90', obs: curve.observedP90, tgt: curve.targetP90, color: 'dimmed' },
              ].map((m) => (
                <UnstyledButton
                  key={m.id}
                  type="button"
                  aria-label={`${m.label} marker: target ${fmtValue(m.tgt)}, actual ${fmtValue(m.obs)}`}
                  aria-pressed={activeMarker === m.id}
                  onFocus={() => setActiveMarker(m.id)}
                  onBlur={() => setActiveMarker((prev) => (prev === m.id ? null : prev))}
                  onClick={() => setActiveMarker((prev) => (prev === m.id ? null : m.id))}
                  style={{
                    padding: '2px 6px',
                    borderRadius: 4,
                    border: activeMarker === m.id ? '1px solid var(--mantine-color-indigo-5)' : '1px solid transparent',
                  }}
                >
                  <Text size="11px" c={m.color} className="sdg-num">
                    {m.label}: <strong>{fmtValue(m.obs)}</strong> (target {fmtValue(m.tgt)})
                  </Text>
                </UnstyledButton>
              ))}
            </Group>
            <Text size="11px" c="indigo" aria-live="polite" className="sdg-num">
              {activeMarkerObj
                ? `${activeMarkerObj.label}: Target ${fmtValue(activeMarkerObj.target)} vs Actual ${fmtValue(activeMarkerObj.observed)}`
                : 'Bars: Observed · Line: Target PDF'}
            </Text>
          </Group>

          {showTable && (
            <section
              // biome-ignore lint/a11y/noNoninteractiveTabindex: Keyboard-scrollable overflow data region (WCAG 2.1.1)
              tabIndex={0}
              aria-label={`Histogram bins for ${curve.table}.${curve.column}`}
              style={{ maxHeight: 200, overflow: 'auto' }}
            >
              <Table striped withTableBorder fz="xs">
                <Table.Thead style={{ position: 'sticky', top: 0, background: 'var(--sdg-surface-bg)' }}>
                  <Table.Tr>
                    <Table.Th>Bin</Table.Th>
                    <Table.Th>Range</Table.Th>
                    <Table.Th ta="right">Target Density</Table.Th>
                    <Table.Th ta="right">Observed Share</Table.Th>
                  </Table.Tr>
                </Table.Thead>
                <Table.Tbody>
                  {binCount > 0 ? (
                    Array.from({ length: binCount }, (_, i) => {
                      const lo = binMin + i * step;
                      const hi = lo + step;
                      return (
                        <Table.Tr key={`row-${lo.toFixed(6)}-${hi.toFixed(6)}`}>
                          <Table.Td className="sdg-num">{i + 1}</Table.Td>
                          <Table.Td ff="monospace" className="sdg-num">
                            {fmtValue(lo)} – {fmtValue(hi)}
                          </Table.Td>
                          <Table.Td ta="right" className="sdg-num">
                            {((targetBins[i] ?? 0) * 100).toFixed(1)}%
                          </Table.Td>
                          <Table.Td ta="right" className="sdg-num">
                            {((observedBins[i] ?? 0) * 100).toFixed(1)}%
                          </Table.Td>
                        </Table.Tr>
                      );
                    })
                  ) : (
                    <Table.Tr>
                      <Table.Td colSpan={4} ta="center" c="dimmed">
                        P10 {fmtValue(curve.observedP10)} · Median {fmtValue(curve.observedMedian)} · P90{' '}
                        {fmtValue(curve.observedP90)}
                      </Table.Td>
                    </Table.Tr>
                  )}
                </Table.Tbody>
              </Table>
            </section>
          )}
        </Stack>
      </Paper>
    );
  }

  if (!categorical) return null;

  const shares = categorical.shares ?? [];
  const catSlotW = shares.length > 0 ? plotW / shares.length : plotW;

  return (
    <Paper withBorder p="xs" radius="sm" bg="var(--sdg-surface-subtle)">
      <Stack gap="xs">
        <Group justify="space-between" align="center" wrap="wrap" gap="xs">
          <Group gap={6} wrap="wrap">
            <Text size="xs" fw={700} ff="monospace">
              {categorical.table}.{categorical.column}
            </Text>
            <Badge size="xs" variant="light" color={categorical.status === 'PASS' ? 'teal' : 'orange'}>
              TVD {categorical.totalVariationDistance.toFixed(3)}
            </Badge>
            <Badge size="xs" variant="outline" color="gray" className="sdg-num">
              n={categorical.sampleCount.toLocaleString()}
            </Badge>
          </Group>
          <Group gap={6} wrap="nowrap">
            <Button
              size="compact-xs"
              variant="subtle"
              aria-expanded={showTable}
              leftSection={<TableProperties size={12} aria-hidden="true" />}
              onClick={() => setShowTable((prev) => !prev)}
            >
              {showTable ? 'Hide Data Table' : 'View Data Table'}
            </Button>
            <Button
              size="compact-xs"
              variant="light"
              color="indigo"
              leftSection={<ExternalLink size={12} aria-hidden="true" />}
              onClick={() => onOpenColumnInspector?.(categorical.table, categorical.column)}
            >
              Open Column Inspector
            </Button>
          </Group>
        </Group>

        {shares.length > 0 ? (
          <svg
            viewBox={`0 0 ${width} ${height}`}
            width="100%"
            height={height}
            role="img"
            aria-labelledby={titleId}
            style={{ display: 'block', overflow: 'visible' }}
          >
            <title id={titleId}>
              {`Category shares for ${categorical.table}.${categorical.column}, TVD ${categorical.totalVariationDistance.toFixed(3)}`}
            </title>
            <line
              x1={padX}
              y1={padTop + plotH}
              x2={padX + plotW}
              y2={padTop + plotH}
              stroke="var(--mantine-color-gray-4)"
              strokeWidth={1}
            />
            {shares.map((s, i) => {
              const barW = Math.max(3, Math.min(18, (catSlotW - 6) / 2));
              const gx = padX + i * catSlotW + (catSlotW - barW * 2 - 2) / 2;
              const expH = (Math.min(100, Math.max(0, s.expectedPct)) / 100) * plotH;
              const obsH = (Math.min(100, Math.max(0, s.observedPct)) / 100) * plotH;
              const shortLabel = s.label.length > 8 ? `${s.label.slice(0, 7)}…` : s.label;
              return (
                <g key={s.label}>
                  <title>{`${s.label}: expected ${s.expectedPct.toFixed(1)}%, observed ${s.observedPct.toFixed(1)}%`}</title>
                  <rect
                    x={gx}
                    y={padTop + plotH - expH}
                    width={barW}
                    height={expH}
                    rx={1}
                    fill="var(--mantine-color-gray-5)"
                    fillOpacity={0.55}
                  />
                  <rect
                    x={gx + barW + 2}
                    y={padTop + plotH - obsH}
                    width={barW}
                    height={obsH}
                    rx={1}
                    fill="var(--mantine-color-indigo-6)"
                    fillOpacity={0.85}
                  />
                  <text
                    x={gx + barW}
                    y={height - 4}
                    fontSize="9"
                    textAnchor="middle"
                    fill="var(--mantine-color-dimmed)"
                  >
                    {shortLabel}
                  </text>
                </g>
              );
            })}
          </svg>
        ) : (
          <Text size="xs" c="dimmed">
            Top expected: {categorical.topExpected} · Top observed: {categorical.topObserved}
          </Text>
        )}

        {showTable && shares.length > 0 && (
          <Table striped withTableBorder fz="xs">
            <Table.Thead>
              <Table.Tr>
                <Table.Th>Category</Table.Th>
                <Table.Th ta="right">Expected %</Table.Th>
                <Table.Th ta="right">Observed %</Table.Th>
              </Table.Tr>
            </Table.Thead>
            <Table.Tbody>
              {shares.map((s) => (
                <Table.Tr key={s.label}>
                  <Table.Td ff="monospace">{s.label}</Table.Td>
                  <Table.Td ta="right" className="sdg-num">
                    {s.expectedPct.toFixed(1)}%
                  </Table.Td>
                  <Table.Td ta="right" fw={600} className="sdg-num">
                    {s.observedPct.toFixed(1)}%
                  </Table.Td>
                </Table.Tr>
              ))}
            </Table.Tbody>
          </Table>
        )}
      </Stack>
    </Paper>
  );
}
