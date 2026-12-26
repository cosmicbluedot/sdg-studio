import { Alert, Badge, Button, Code, CopyButton, Group, Paper, Stack, Table, Text } from '@mantine/core';
import { AlertTriangle, Check, Copy, Layers } from 'lucide-react';
import { useMemo } from 'react';
import type { ShardAllocation, ShardPlanResponse } from '../../types';
import { StudioDrawer } from '../ui';

export interface ShardPlanPreviewModalProps {
  opened: boolean;
  plan: ShardPlanResponse | null;
  onClose: () => void;
}

interface TreemapRect {
  shard: ShardAllocation;
  x: number;
  y: number;
  w: number;
  h: number;
}

const SHARD_FILLS = [
  'var(--mantine-color-indigo-6)',
  'var(--mantine-color-teal-6)',
  'var(--mantine-color-blue-6)',
  'var(--mantine-color-violet-6)',
  'var(--mantine-color-cyan-7)',
  'var(--mantine-color-grape-6)',
  'var(--mantine-color-indigo-4)',
  'var(--mantine-color-teal-4)',
];

function worstAspectRatio(rowAreas: number[], shortSide: number): number {
  if (rowAreas.length === 0 || shortSide <= 0) return Infinity;
  let sum = 0;
  let minA = Infinity;
  let maxA = 0;
  for (const a of rowAreas) {
    sum += a;
    if (a < minA) minA = a;
    if (a > maxA) maxA = a;
  }
  const s2 = sum * sum;
  const w2 = shortSide * shortSide;
  return Math.max((w2 * maxA) / s2, s2 / (w2 * Math.max(1e-9, minA)));
}

/**
 * Pure squarified treemap layout (Bruls, Huizing, van Wijk) partitioning [width x height]
 * proportionally to each shard's estimated row count.
 */
export function computeShardTreemapLayout(
  shards: readonly ShardAllocation[],
  width: number,
  height: number
): TreemapRect[] {
  if (shards.length === 0 || width <= 0 || height <= 0) return [];
  const positive = shards.filter((s) => s.estimatedRows > 0);
  const items = positive.length > 0 ? [...positive] : [...shards];
  const totalValue = positive.length > 0 ? items.reduce((acc, s) => acc + s.estimatedRows, 0) : items.length;
  const totalArea = width * height;

  const nodes = items
    .map((shard) => ({
      shard,
      area: ((positive.length > 0 ? shard.estimatedRows : 1) / totalValue) * totalArea,
    }))
    .sort((a, b) => b.area - a.area);

  const rects: TreemapRect[] = [];
  let rx = 0;
  let ry = 0;
  let rw = width;
  let rh = height;
  let row: typeof nodes = [];

  function layoutRow(currentRow: typeof nodes) {
    if (currentRow.length === 0) return;
    const rowArea = currentRow.reduce((s, n) => s + n.area, 0);
    if (rw >= rh) {
      const stripW = rh > 0 ? rowArea / rh : 0;
      let cy = ry;
      for (const n of currentRow) {
        const h = stripW > 0 ? n.area / stripW : 0;
        rects.push({ shard: n.shard, x: rx, y: cy, w: stripW, h });
        cy += h;
      }
      rx += stripW;
      rw = Math.max(0, rw - stripW);
    } else {
      const stripH = rw > 0 ? rowArea / rw : 0;
      let cx = rx;
      for (const n of currentRow) {
        const w = stripH > 0 ? n.area / stripH : 0;
        rects.push({ shard: n.shard, x: cx, y: ry, w, h: stripH });
        cx += w;
      }
      ry += stripH;
      rh = Math.max(0, rh - stripH);
    }
  }

  for (const node of nodes) {
    const shortSide = Math.min(rw, rh);
    if (row.length === 0) {
      row.push(node);
      continue;
    }
    const curWorst = worstAspectRatio(
      row.map((r) => r.area),
      shortSide
    );
    const nextWorst = worstAspectRatio(
      [...row, node].map((r) => r.area),
      shortSide
    );
    if (nextWorst <= curWorst) {
      row.push(node);
    } else {
      layoutRow(row);
      row = [node];
    }
  }
  layoutRow(row);
  return rects;
}

function skewColor(skew: number): string {
  if (skew <= 1.25) return 'teal';
  if (skew <= 1.75) return 'orange';
  return 'red';
}

export function ShardPlanPreviewModal({ opened, plan, onClose }: ShardPlanPreviewModalProps) {
  const width = 640;
  const height = 210;
  const rects = useMemo(() => (plan ? computeShardTreemapLayout(plan.shards, width, height) : []), [plan]);

  const zeroShards = useMemo(() => (plan ? plan.shards.filter((s) => s.estimatedRows === 0) : []), [plan]);

  return (
    <StudioDrawer
      opened={opened}
      onClose={onClose}
      tier="wide"
      title="Horizontal Shard Plan Preview"
      subtitle="Dry-run shard balance allocation and Helm values for Kubernetes Indexed Jobs."
      icon={<Layers size={16} aria-hidden="true" />}
      badge={
        plan ? (
          <Badge size="xs" variant="light" color={skewColor(plan.skewRatio)}>
            Skew {plan.skewRatio.toFixed(2)}x
          </Badge>
        ) : undefined
      }
      footer={
        <Button size="xs" variant="default" onClick={onClose}>
          Close
        </Button>
      }
    >
      {plan && (
        <Stack gap="md">
          <Group gap="xs" wrap="wrap">
            <Badge size="sm" variant="light" color="indigo">
              Mode: {plan.mode}
            </Badge>
            <Badge size="sm" variant="light" color="gray">
              Phase: {plan.phase}
            </Badge>
            <Badge size="sm" variant="outline" color="gray">
              {plan.shardCount} {plan.shardCount === 1 ? 'Shard' : 'Shards'}
            </Badge>
            <Badge size="sm" variant="outline" color="gray" className="sdg-num">
              {plan.totalEstimatedRows.toLocaleString()} Total Est. Rows
            </Badge>
            {plan.rootTable && (
              <Badge size="sm" variant="light" color="teal" tt="none" ff="monospace">
                Root: {plan.rootTable}
              </Badge>
            )}
          </Group>

          {plan.warnings.length > 0 && (
            <Alert color="orange" variant="light" icon={<AlertTriangle size={15} />} title="Planner Notes">
              <Stack gap={2}>
                {plan.warnings.map((w) => (
                  <Text key={w} size="xs">
                    {w}
                  </Text>
                ))}
              </Stack>
            </Alert>
          )}

          <Paper withBorder p="sm" radius="md">
            <Stack gap="xs">
              <Group justify="space-between" align="center" wrap="wrap">
                <Text size="xs" fw={700} tt="uppercase" c="dimmed">
                  Shard Balance Treemap
                </Text>
                <Text size="11px" c="dimmed">
                  Tile area is proportional to estimated rows per shard
                </Text>
              </Group>

              <svg
                viewBox={`0 0 ${width} ${height}`}
                width="100%"
                height={height}
                role="img"
                aria-label={`Shard balance treemap across ${plan.shardCount} shards with skew ratio ${plan.skewRatio.toFixed(2)}x`}
                style={{ display: 'block', borderRadius: 6, overflow: 'hidden' }}
              >
                <title>
                  Shard Balance Treemap ({plan.mode}, {plan.shardCount} shards, skew {plan.skewRatio.toFixed(2)}x)
                </title>
                {rects.map((r) => {
                  const pad = 2;
                  const rx = r.x + pad;
                  const ry = r.y + pad;
                  const rw = Math.max(0, r.w - pad * 2);
                  const rh = Math.max(0, r.h - pad * 2);
                  const fill = SHARD_FILLS[r.shard.shardIndex % SHARD_FILLS.length];
                  const showLabel = rw >= 58 && rh >= 30;
                  const showSubLabel = rw >= 82 && rh >= 48;
                  return (
                    <g key={r.shard.shardIndex}>
                      <title>
                        {`Shard ${r.shard.shardIndex}: ${r.shard.estimatedRows.toLocaleString()} rows (${r.shard.weightPct.toFixed(1)}%), ${r.shard.tableCount} tables`}
                      </title>
                      <rect
                        x={rx}
                        y={ry}
                        width={rw}
                        height={rh}
                        rx={4}
                        fill={fill}
                        fillOpacity={0.86}
                        stroke="var(--sdg-surface-bg)"
                        strokeWidth={1}
                      />
                      {showLabel && (
                        <text x={rx + 8} y={ry + 18} fill="#ffffff" fontSize="12" fontWeight="700">
                          {`Shard #${r.shard.shardIndex}`}
                        </text>
                      )}
                      {showSubLabel && (
                        <text x={rx + 8} y={ry + 35} fill="rgba(255,255,255,0.92)" fontSize="11">
                          {`${r.shard.estimatedRows.toLocaleString()} rows (${r.shard.weightPct.toFixed(1)}%)`}
                        </text>
                      )}
                    </g>
                  );
                })}
              </svg>

              {zeroShards.length > 0 && plan.totalEstimatedRows > 0 && (
                <Text size="11px" c="dimmed">
                  Zero-row shards omitted from treemap area: {zeroShards.map((s) => `#${s.shardIndex}`).join(', ')}
                </Text>
              )}
            </Stack>
          </Paper>

          <section
            // biome-ignore lint/a11y/noNoninteractiveTabindex: Keyboard-scrollable overflow data region (WCAG 2.1.1)
            tabIndex={0}
            aria-label="Shard allocation breakdown"
            className="sdg-table-region"
            style={{ maxHeight: 240, overflow: 'auto' }}
          >
            <Table striped highlightOnHover withTableBorder fz="xs">
              <Table.Thead style={{ position: 'sticky', top: 0, zIndex: 1, background: 'var(--sdg-surface-bg)' }}>
                <Table.Tr>
                  <Table.Th scope="col" w={90}>
                    Shard
                  </Table.Th>
                  <Table.Th scope="col">Assigned Tables</Table.Th>
                  <Table.Th scope="col" ta="right" w={120}>
                    Est. Rows
                  </Table.Th>
                  <Table.Th scope="col" ta="right" w={90}>
                    Weight %
                  </Table.Th>
                </Table.Tr>
              </Table.Thead>
              <Table.Tbody>
                {plan.shards.map((s) => (
                  <Table.Tr key={s.shardIndex}>
                    <Table.Td fw={600} className="sdg-num">
                      Shard #{s.shardIndex}
                    </Table.Td>
                    <Table.Td ff="monospace">
                      {s.assignedTables.length === 0 ? (
                        <Text span size="xs" c="dimmed">
                          — (0 tables)
                        </Text>
                      ) : (
                        s.assignedTables.join(', ')
                      )}
                    </Table.Td>
                    <Table.Td ta="right" fw={600} className="sdg-num">
                      {s.estimatedRows.toLocaleString()}
                    </Table.Td>
                    <Table.Td ta="right" className="sdg-num">
                      {s.weightPct.toFixed(1)}%
                    </Table.Td>
                  </Table.Tr>
                ))}
              </Table.Tbody>
            </Table>
          </section>

          <Paper withBorder p="sm" radius="md">
            <Stack gap="xs">
              <Group justify="space-between" align="center">
                <Text size="xs" fw={700} tt="uppercase" c="dimmed">
                  Helm Indexed Job Values (shardedJob)
                </Text>
                <CopyButton value={plan.helmValuesYaml}>
                  {({ copied, copy }) => (
                    <Button
                      size="compact-xs"
                      variant="light"
                      color={copied ? 'teal' : 'indigo'}
                      leftSection={
                        copied ? <Check size={12} aria-hidden="true" /> : <Copy size={12} aria-hidden="true" />
                      }
                      onClick={copy}
                    >
                      {copied ? 'Copied Helm YAML' : 'Copy Helm YAML'}
                    </Button>
                  )}
                </CopyButton>
              </Group>
              <Code block fz="xs">
                {plan.helmValuesYaml}
              </Code>
            </Stack>
          </Paper>
        </Stack>
      )}
    </StudioDrawer>
  );
}

export default ShardPlanPreviewModal;
