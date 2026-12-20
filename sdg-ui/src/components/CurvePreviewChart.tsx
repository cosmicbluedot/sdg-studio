import { useEffect, useId, useMemo, useRef, useState } from 'react';
import { Badge, Box, Button, Group, Loader, Paper, Stack, Text } from '@mantine/core';
import { api } from '../api';
import type { ColumnRuleConfig } from '../types';
import { withStableKeys } from '../utils/listKeys';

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

/**
 * Live, accessible SVG density/pattern preview backed directly by the server's
 * {@code /api/stats/preview-curve} engine so the visualization never drifts from
 * generated values.
 */
function formatDynamicExpr(expr?: string): string {
  if (!expr) return 'bound';
  return expr
    .replace(/#fk\[['"]([^'"]+)['"]\]\[['"]([^'"]+)['"]\]/g, '$1.$2')
    .replace(/#parent\[['"]([^'"]+)['"]\]/g, 'parent.$1')
    .replace(/#row\[['"]([^'"]+)['"]\]/g, '$1');
}

export function CurvePreviewChart({ rule, min, max, logicalType }: CurvePreviewChartProps) {
  const gradId = useId();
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
    <Paper withBorder p="xs" radius="sm" bg="var(--mantine-color-body)">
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
          <Stack gap={2}>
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

interface ScatterPreviewChartProps {
  labelX: string;
  labelY: string;
  ruleX?: ColumnRuleConfig;
  ruleY?: ColumnRuleConfig;
  r: number;
  tailDegreesOfFreedom?: number;
}

/**
 * Compact 2D scatter-plot preview showing how two columns move together under a
 * Gaussian or Student-t Copula at correlation {@code r}.
 */
export function ScatterPreviewChart({
  labelX,
  labelY,
  ruleX,
  ruleY,
  r,
  tailDegreesOfFreedom,
}: ScatterPreviewChartProps) {
  const [pts, setPts] = useState<{ x: number; y: number }[]>([]);
  const [obsR, setObsR] = useState<number | null>(null);
  const [error, setError] = useState<string | null>(null);

  const key = useMemo(
    () =>
      JSON.stringify({
        r: Math.round(r * 100) / 100,
        df: tailDegreesOfFreedom,
        dx: ruleX?.distribution,
        dy: ruleY?.distribution,
        mx: ruleX?.min,
        xx: ruleX?.max,
        my: ruleY?.min,
        xy: ruleY?.max,
      }),
    [r, tailDegreesOfFreedom, ruleX, ruleY]
  );

  const latestScatterParamsRef = useRef({ ruleX, ruleY, r, tailDegreesOfFreedom });
  latestScatterParamsRef.current = { ruleX, ruleY, r, tailDegreesOfFreedom };

  useEffect(() => {
    if (!key) return;
    const controller = new AbortController();
    const timer = window.setTimeout(async () => {
      try {
        const params = latestScatterParamsRef.current;
        const res = await api.previewScatter(
          {
            ruleX: params.ruleX,
            ruleY: params.ruleY,
            r: params.r,
            tailDegreesOfFreedom: params.tailDegreesOfFreedom,
            count: 110,
            seed: 1337,
          },
          controller.signal
        );
        if (!controller.signal.aborted) {
          setPts(res.points);
          setObsR(res.observedR);
          setError(null);
        }
      } catch (err) {
        if (!controller.signal.aborted) {
          setError(err instanceof Error ? err.message : 'Preview unavailable');
        }
      }
    }, 180);
    return () => {
      window.clearTimeout(timer);
      controller.abort();
    };
  }, [key]);

  const width = 220;
  const height = 110;
  const pad = 14;

  const { minX, maxX, minY, maxY } = useMemo(() => {
    if (pts.length === 0) return { minX: 0, maxX: 1, minY: 0, maxY: 1 };
    let loX = Infinity;
    let hiX = -Infinity;
    let loY = Infinity;
    let hiY = -Infinity;
    for (const p of pts) {
      if (p.x < loX) loX = p.x;
      if (p.x > hiX) hiX = p.x;
      if (p.y < loY) loY = p.y;
      if (p.y > hiY) hiY = p.y;
    }
    return {
      minX: loX,
      maxX: hiX === loX ? loX + 1 : hiX,
      minY: loY,
      maxY: hiY === loY ? loY + 1 : hiY,
    };
  }, [pts]);

  const color =
    r >= 0.25
      ? 'var(--mantine-color-teal-6)'
      : r <= -0.25
        ? 'var(--mantine-color-orange-6)'
        : 'var(--mantine-color-indigo-5)';

  return (
    <Paper withBorder p={6} radius="sm" bg="var(--mantine-color-body)">
      <Group justify="space-between" mb={2}>
        <Text size="10px" fw={600} c="dimmed" truncate maw={140}>
          {labelX} ↔ {labelY}
        </Text>
        <Group gap={4}>
          {tailDegreesOfFreedom != null && tailDegreesOfFreedom > 2 && (
            <Badge size="xs" variant="default" color="gray">
              Student-t (df={tailDegreesOfFreedom})
            </Badge>
          )}
          <Badge size="xs" variant="light" color={r >= 0.25 ? 'teal' : r <= -0.25 ? 'orange' : 'gray'}>
            r = {r.toFixed(2)}
            {obsR != null ? ` (sample ${obsR.toFixed(2)})` : ''}
          </Badge>
        </Group>
      </Group>
      {error && pts.length === 0 ? (
        <Text size="11px" c="orange" py={12} ta="center" aria-live="polite">
          Preview unavailable: {error}
        </Text>
      ) : (
        <svg
          viewBox={`0 0 ${width} ${height}`}
          width="100%"
          height={height}
          role="img"
          aria-label={`Scatter plot of ${labelX} versus ${labelY} at correlation ${r.toFixed(2)}`}
        >
          <line
            x1={pad}
            y1={height - pad}
            x2={width - 6}
            y2={height - pad}
            stroke="var(--mantine-color-gray-4)"
            strokeWidth="1"
          />
          <line x1={pad} y1={6} x2={pad} y2={height - pad} stroke="var(--mantine-color-gray-4)" strokeWidth="1" />
          {withStableKeys(pts, (p) => `${p.x}:${p.y}`).map(({ item: p, key: ptKey }) => {
            const cx = pad + ((p.x - minX) / (maxX - minX)) * (width - pad - 10);
            const cy = height - pad - ((p.y - minY) / (maxY - minY)) * (height - pad - 10);
            return <circle key={ptKey} cx={cx} cy={cy} r={2.2} fill={color} fillOpacity={0.7} />;
          })}
        </svg>
      )}
    </Paper>
  );
}

interface DriftPreviewChartProps {
  columnName: string;
  min?: number;
  max?: number;
  start?: number;
  autocorrelation: number;
  driftPerStep?: number;
  driftPctPerStep?: number;
  shockStdDev?: number;
}

const DRIFT_COLORS = ['var(--mantine-color-indigo-6)', 'var(--mantine-color-gray-6)', 'var(--mantine-color-teal-6)'];

/**
 * Compact 3-path AR(1) / Random-Walk sparkline preview backed by {@code /api/stats/preview-drift}.
 */
export function DriftPreviewChart({
  columnName,
  min,
  max,
  start,
  autocorrelation,
  driftPerStep,
  driftPctPerStep,
  shockStdDev,
}: DriftPreviewChartProps) {
  const [data, setData] = useState<{ min: number; max: number; start: number; paths: number[][] } | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const key = useMemo(
    () =>
      JSON.stringify({
        min,
        max,
        start,
        phi: Math.round(autocorrelation * 100) / 100,
        drift: driftPerStep ?? 0,
        driftPct: driftPctPerStep ?? 0,
        shock: shockStdDev,
      }),
    [min, max, start, autocorrelation, driftPerStep, driftPctPerStep, shockStdDev]
  );

  const latestDriftParamsRef = useRef({
    min,
    max,
    start,
    autocorrelation,
    driftPerStep,
    driftPctPerStep,
    shockStdDev,
  });
  latestDriftParamsRef.current = {
    min,
    max,
    start,
    autocorrelation,
    driftPerStep,
    driftPctPerStep,
    shockStdDev,
  };

  useEffect(() => {
    if (!key) return;
    const controller = new AbortController();
    const timer = window.setTimeout(async () => {
      setLoading(true);
      try {
        const p = latestDriftParamsRef.current;
        const res = await api.previewDrift(
          {
            min: p.min,
            max: p.max,
            start: p.start,
            autocorrelation: p.autocorrelation,
            driftPerStep: p.driftPerStep,
            driftPctPerStep: p.driftPctPerStep,
            shockStdDev: p.shockStdDev,
            steps: 24,
            paths: 3,
            seed: 2026,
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
  }, [key]);

  const width = 360;
  const height = 74;
  const padX = 8;
  const padTop = 6;
  const padBottom = 14;
  const plotW = width - padX * 2;
  const plotH = height - padTop - padBottom;

  const { loY, hiY } = useMemo(() => {
    if (!data || data.paths.length === 0) return { loY: min ?? 0, hiY: max ?? 1000 };
    let lo = data.start;
    let hi = data.start;
    for (const path of data.paths) {
      for (const v of path) {
        if (v < lo) lo = v;
        if (v > hi) hi = v;
      }
    }
    const pad = Math.max(1e-3, (hi - lo) * 0.12);
    return {
      loY: Math.max(data.min, lo - pad),
      hiY: Math.min(data.max, hi + pad) <= Math.max(data.min, lo - pad) ? data.max : Math.min(data.max, hi + pad),
    };
  }, [data, min, max]);

  const mapY = (v: number) => padTop + plotH * (1 - Math.min(1, Math.max(0, (v - loY) / Math.max(1e-6, hiY - loY))));

  return (
    <Paper withBorder p={6} radius="sm" bg="var(--mantine-color-body)">
      <Group justify="space-between" mb={2}>
        <Group gap={6}>
          <Text size="10px" fw={600} c="dimmed">
            Sample Trajectories ({columnName} · 3 entities, 24 steps)
          </Text>
          <Badge size="xs" variant="default" color="gray">
            {autocorrelation >= 0.999 ? 'Random Walk' : `φ = ${autocorrelation.toFixed(2)}`}
          </Badge>
        </Group>
        {loading && <Loader size={10} />}
      </Group>
      {error && !data ? (
        <Text size="11px" c="orange" py={10} ta="center" aria-live="polite">
          Preview unavailable: {error}
        </Text>
      ) : (
        <svg
          viewBox={`0 0 ${width} ${height}`}
          width="100%"
          height={height}
          role="img"
          aria-label={`Simulated 24-step time-series drift preview for ${columnName}`}
        >
          {data && (
            <line
              x1={padX}
              y1={mapY(data.start)}
              x2={padX + plotW}
              y2={mapY(data.start)}
              stroke="var(--mantine-color-gray-4)"
              strokeDasharray="3 2"
              strokeWidth="1"
            />
          )}
          {withStableKeys(data?.paths ?? [], (series) => series.map((v) => v.toFixed(2)).join(',')).map(
            ({ item: series, key: pathKey, index: pi }) => {
              const d = series
                .map((v, ti) => {
                  const x = padX + (series.length <= 1 ? 0 : (ti / (series.length - 1)) * plotW);
                  return `${ti === 0 ? 'M' : 'L'}${x.toFixed(1)},${mapY(v).toFixed(1)}`;
                })
                .join(' ');
              return (
                <path
                  key={pathKey}
                  d={d}
                  fill="none"
                  stroke={DRIFT_COLORS[pi % DRIFT_COLORS.length]}
                  strokeWidth={pi === 0 ? 1.8 : 1.3}
                  strokeOpacity={pi === 0 ? 0.95 : 0.65}
                  strokeLinejoin="round"
                />
              );
            }
          )}
          <text x={padX} y={height - 2} fontSize="8.5" fill="var(--mantine-color-dimmed)">
            range {fmtShort(loY)} – {fmtShort(hiY)}
          </text>
          <text x={padX + plotW} y={height - 2} fontSize="8.5" textAnchor="end" fill="var(--mantine-color-dimmed)">
            step 1 → 24
          </text>
        </svg>
      )}
    </Paper>
  );
}
