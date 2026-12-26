import { Badge, Box, Button, Group, Loader, Paper, Stack, Text } from '@mantine/core';
import { useEffect, useId, useMemo, useRef, useState } from 'react';
import { api } from '../api';
import type { ColumnRuleConfig } from '../types';
import { withStableKeys } from '../utils/listKeys';

export { DriftPreviewChart } from './charts/DriftPreviewChart';
export { ScatterPreviewChart } from './charts/ScatterPreviewChart';

interface CurvePreviewChartProps {
  rule: ColumnRuleConfig;
  min?: number;
  max?: number;
  logicalType: string;
}

function fmtShort(v: number): string {
  const av = Math.abs(v);
  if (av >= 1_000_000) return `${(v / 1_000_000).toFixed(1)}M`;
  if (av >= 10_000) return `${(v / 1_000).toFixed(1)}k`;
  if (Math.abs(v - Math.round(v)) < 1e-4) return String(Math.round(v));
  return av >= 100 ? v.toFixed(1) : v.toFixed(2);
}

function formatDynamicExpr(expr?: string): string {
  if (!expr) return 'bound';
  return expr
    .replace(/#fk\[['"]([^'"]+)['"]\]\[['"]([^'"]+)['"]\]/g, '$1.$2')
    .replace(/#parent\[['"]([^'"]+)['"]\]/g, 'parent.$1')
    .replace(/#row\[['"]([^'"]+)['"]\]/g, '$1');
}

/**
 * Live, accessible SVG density/pattern preview backed directly by the server's
 * {@code /api/stats/preview-curve} engine so the visualization never drifts from
 * generated values.
 */
export function CurvePreviewChart({ rule, min, max, logicalType }: CurvePreviewChartProps) {
  const gradId = useId();
  const summaryId = useId();
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [retryTick, setRetryTick] = useState(0);
  const [showIllustrative, setShowIllustrative] = useState(false);
  const hasDynamicDateBounds =
    (logicalType === 'DATE' || logicalType === 'TIMESTAMP') &&
    Boolean(rule.startDate?.includes('#') || rule.endDate?.includes('#'));
  const [data, setData] = useState<{
    distribution: string;
    temporal: boolean;
    points: { x: number; label: string; density: number }[];
    samples: string[];
    summary: {
      min: number;
      p10: number;
      median: number;
      p90: number;
      max: number;
      zeroRate: number;
    } | null;
  } | null>(null);

  const payloadKey = useMemo(
    () =>
      JSON.stringify({
        distribution: rule.distribution,
        min: min ?? rule.min,
        max: max ?? rule.max,
        mean: rule.mean,
        stdDev: rule.stdDev,
        median: rule.median,
        p10: rule.p10,
        p90: rule.p90,
        alpha: rule.alpha,
        beta: rule.beta,
        dispersion: rule.dispersion,
        whatIf: rule.whatIf,
        zeroRate: rule.zeroRate,
        quantiles: rule.quantiles,
        seasonalPattern: rule.seasonalPattern,
        startDate: rule.startDate,
        endDate: rule.endDate,
        businessDaysOnly: rule.businessDaysOnly,
        logicalType,
      }),
    [rule, min, max, logicalType]
  );

  const latestCurveParamsRef = useRef({ rule, min, max, logicalType });
  latestCurveParamsRef.current = { rule, min, max, logicalType };

  useEffect(() => {
    if (hasDynamicDateBounds && !showIllustrative) {
      setData(null);
      setError(null);
      setLoading(false);
      return;
    }
    if (!payloadKey || retryTick < 0) return;
    const controller = new AbortController();
    const timer = window.setTimeout(async () => {
      setLoading(true);
      setError(null);
      try {
        const { rule: r, min: mn, max: mx, logicalType: lt } = latestCurveParamsRef.current;
        const res = await api.previewCurve(
          {
            rule: r,
            min: mn,
            max: mx,
            logicalType: lt,
            buckets: 28,
            sampleCount: 5,
            seed: 42,
          },
          controller.signal
        );
        if (!controller.signal.aborted) {
          setData(res);
          setError(null);
        }
      } catch (err) {
        if (!controller.signal.aborted) {
          setError(err instanceof Error ? err.message : 'Preview unavailable');
        }
      } finally {
        if (!controller.signal.aborted) setLoading(false);
      }
    }, 180);

    return () => {
      window.clearTimeout(timer);
      controller.abort();
    };
  }, [payloadKey, retryTick, hasDynamicDateBounds, showIllustrative]);

  const width = 360;
  const height = 86;
  const padX = 8;
  const padTop = 8;
  const padBottom = 16;
  const plotW = width - padX * 2;
  const plotH = height - padTop - padBottom;

  const pts = data?.points ?? [];
  const summary = data?.summary ?? null;
  const firstLabel = pts.length > 0 ? pts[0].label : '';
  const lastLabel = pts.length > 0 ? pts[pts.length - 1].label : '';

  const markerX = (val: number | undefined): number | null => {
    if (val == null || !summary || summary.max <= summary.min) return null;
    const frac = Math.min(1, Math.max(0, (val - summary.min) / (summary.max - summary.min)));
    return padX + frac * plotW;
  };

  const linePath = useMemo(() => {
    if (pts.length === 0) return '';
    return pts
      .map((p, i) => {
        const x = padX + (pts.length === 1 ? plotW / 2 : (i / (pts.length - 1)) * plotW);
        const y = padTop + plotH * (1 - Math.min(1, Math.max(0, p.density)));
        return `${i === 0 ? 'M' : 'L'}${x.toFixed(1)},${y.toFixed(1)}`;
      })
      .join(' ');
  }, [pts, plotW, plotH]);

  const areaPath = linePath
    ? `${linePath} L${(padX + plotW).toFixed(1)},${(padTop + plotH).toFixed(1)} L${padX},${(padTop + plotH).toFixed(1)} Z`
    : '';

  const medX = markerX(summary?.median);
  const p10X = markerX(summary?.p10);
  const p90X = markerX(summary?.p90);

  if (hasDynamicDateBounds && !showIllustrative) {
    return (
      <Paper withBorder px="sm" py={8} radius="sm" bg="var(--sdg-surface-subtle)">
        <Group justify="space-between" gap="xs" wrap="wrap">
          <Text size="xs" c="dimmed">
            Relative range evaluated per row from{' '}
            <Text span ff="monospace" c="var(--sdg-ink)" fw={500}>
              {formatDynamicExpr(rule.startDate)}
            </Text>{' '}
            →{' '}
            <Text span ff="monospace" c="var(--sdg-ink)" fw={500}>
              {formatDynamicExpr(rule.endDate)}
            </Text>
            {rule.businessDaysOnly ? ' · weekdays only' : ''}.
          </Text>
          <Button size="compact-xs" variant="subtle" color="gray" onClick={() => setShowIllustrative(true)}>
            Preview shape
          </Button>
        </Group>
      </Paper>
    );
  }

  return (
    <Paper withBorder p="xs" radius="sm" bg="var(--sdg-surface-bg)">
      <Stack gap={6}>
        <Group justify="space-between" gap="xs">
          <Group gap={6}>
            <Text size="xs" fw={600} c="dimmed">
              Shape Preview
            </Text>
            {data && (
              <Badge size="xs" variant="default" color="gray">
                {data.distribution}
              </Badge>
            )}
            {summary && summary.zeroRate > 0 && (
              <Badge size="xs" variant="light" color="teal">
                {Math.round(summary.zeroRate * 100)}% exact 0
              </Badge>
            )}
            {hasDynamicDateBounds && (
              <Badge size="xs" variant="light" color="gray">
                Illustrative window
              </Badge>
            )}
          </Group>
          <Group gap={6}>
            {hasDynamicDateBounds && (
              <Button size="compact-xs" variant="subtle" color="gray" onClick={() => setShowIllustrative(false)}>
                Hide
              </Button>
            )}
            {loading && <Loader size={12} />}
          </Group>
        </Group>

        {error && !data ? (
          <Group justify="space-between" gap="xs" py={8} aria-live="polite">
            <Text size="xs" c="orange">
              Preview unavailable: {error}
              {error.toLowerCase().includes('sign in') ? ' — refresh the page to sign in again.' : ''}
            </Text>
            <Button size="compact-xs" variant="light" onClick={() => setRetryTick((t) => t + 1)}>
              Retry
            </Button>
          </Group>
        ) : (
          <Box>
            <svg
              viewBox={`0 0 ${width} ${height}`}
              width="100%"
              height={height}
              role="img"
              aria-label={`Preview of ${data?.distribution ?? 'distribution'} shape from ${firstLabel} to ${lastLabel}`}
              aria-describedby={summary ? summaryId : undefined}
              style={{ display: 'block', overflow: 'visible' }}
            >
              <defs>
                <linearGradient id={gradId} x1="0" y1="0" x2="0" y2="1">
                  <stop offset="0%" stopColor="var(--mantine-color-indigo-5)" stopOpacity="0.38" />
                  <stop offset="100%" stopColor="var(--mantine-color-indigo-5)" stopOpacity="0.04" />
                </linearGradient>
              </defs>

              <line
                x1={padX}
                y1={padTop + plotH}
                x2={padX + plotW}
                y2={padTop + plotH}
                stroke="var(--mantine-color-gray-4)"
                strokeWidth="1"
              />

              {data?.temporal ? (
                withStableKeys(pts, (p) => `${p.x}:${p.label}:${p.density}`).map(
                  ({ item: p, key: ptKey, index: i }) => {
                    const bw = Math.max(2, plotW / Math.max(1, pts.length) - 2);
                    const x = padX + (i * plotW) / Math.max(1, pts.length) + 1;
                    const bh = Math.max(1, plotH * Math.min(1, Math.max(0, p.density)));
                    return (
                      <rect
                        key={ptKey}
                        x={x}
                        y={padTop + plotH - bh}
                        width={bw}
                        height={bh}
                        rx={1.5}
                        fill="var(--mantine-color-indigo-5)"
                        fillOpacity={0.78}
                      />
                    );
                  }
                )
              ) : (
                <>
                  {areaPath && <path d={areaPath} fill={`url(#${gradId})`} />}
                  {linePath && (
                    <path
                      d={linePath}
                      fill="none"
                      stroke="var(--mantine-color-indigo-6)"
                      strokeWidth="2"
                      strokeLinejoin="round"
                    />
                  )}
                </>
              )}

              {p10X != null && (
                <line
                  x1={p10X}
                  y1={padTop}
                  x2={p10X}
                  y2={padTop + plotH}
                  stroke="var(--mantine-color-gray-5)"
                  strokeDasharray="2 2"
                  strokeWidth="1"
                />
              )}
              {p90X != null && (
                <line
                  x1={p90X}
                  y1={padTop}
                  x2={p90X}
                  y2={padTop + plotH}
                  stroke="var(--mantine-color-gray-5)"
                  strokeDasharray="2 2"
                  strokeWidth="1"
                />
              )}
              {medX != null && (
                <line
                  x1={medX}
                  y1={padTop}
                  x2={medX}
                  y2={padTop + plotH}
                  stroke="var(--mantine-color-teal-6)"
                  strokeDasharray="3 2"
                  strokeWidth="1.5"
                />
              )}

              <text x={padX} y={height - 2} fontSize="9" fill="var(--mantine-color-dimmed)">
                {firstLabel}
              </text>
              <text x={padX + plotW} y={height - 2} fontSize="9" textAnchor="end" fill="var(--mantine-color-dimmed)">
                {lastLabel}
              </text>
            </svg>
          </Box>
        )}

        {hasDynamicDateBounds && data && (
          <Text size="10px" c="dimmed">
            Actual bounds come from each row&apos;s linked parent/FK date — preview shows the shape over an example
            window.
          </Text>
        )}

        {summary && (
          <Stack gap={2} id={summaryId} aria-label="Distribution percentile summary">
            <Group gap="sm" wrap="wrap">
              <Text size="11px" c="dimmed" className="sdg-num">
                P10:{' '}
                <Text span fw={600} c="var(--mantine-color-text)">
                  {fmtShort(summary.p10)}
                </Text>
              </Text>
              <Text size="11px" c="teal" className="sdg-num">
                Median:{' '}
                <Text span fw={600}>
                  {fmtShort(summary.median)}
                </Text>
              </Text>
              <Text size="11px" c="dimmed" className="sdg-num">
                P90:{' '}
                <Text span fw={600} c="var(--mantine-color-text)">
                  {fmtShort(summary.p90)}
                </Text>
              </Text>
            </Group>
            {!data?.temporal && summary.max > summary.min && (
              <Text size="11px" c="dimmed">
                Half of values fall below{' '}
                <Text span fw={500} c="var(--sdg-ink)">
                  {fmtShort(summary.median)}
                </Text>
                ; 1 in 10 exceed{' '}
                <Text span fw={500} c="var(--sdg-ink)">
                  {fmtShort(summary.p90)}
                </Text>
                .
              </Text>
            )}
          </Stack>
        )}

        {data && data.samples.length > 0 && (
          <Group gap={4} wrap="wrap">
            <Text size="10px" c="dimmed" mr={2}>
              Samples:
            </Text>
            {withStableKeys(data.samples, (s) => s).map(({ item: s, key: sampleKey }) => (
              <Badge key={sampleKey} size="xs" variant="outline" color="gray" ff="monospace">
                {s}
              </Badge>
            ))}
          </Group>
        )}
      </Stack>
    </Paper>
  );
}
