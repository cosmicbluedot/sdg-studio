import { Badge, Group, Loader, Paper, Text } from '@mantine/core';
import { useEffect, useMemo, useRef, useState } from 'react';
import { api } from '../../api';
import { withStableKeys } from '../../utils/listKeys';

export interface DriftPreviewChartProps {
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

function fmtShort(v: number): string {
  const av = Math.abs(v);
  if (av >= 1_000_000) return `${(v / 1_000_000).toFixed(1)}M`;
  if (av >= 10_000) return `${(v / 1_000).toFixed(1)}k`;
  if (Math.abs(v - Math.round(v)) < 1e-4) return String(Math.round(v));
  return av >= 100 ? v.toFixed(1) : v.toFixed(2);
}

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
    <Paper withBorder p={6} radius="sm" bg="var(--sdg-surface-bg)">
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
