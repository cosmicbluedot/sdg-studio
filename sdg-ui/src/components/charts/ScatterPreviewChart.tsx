import { Badge, Group, Paper, Text } from '@mantine/core';
import { useEffect, useMemo, useRef, useState } from 'react';
import { api } from '../../api';
import type { ColumnRuleConfig } from '../../types';
import { withStableKeys } from '../../utils/listKeys';

export interface ScatterPreviewChartProps {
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
    <Paper withBorder p={6} radius="sm" bg="var(--sdg-surface-bg)">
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
