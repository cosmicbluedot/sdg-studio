import { MantineProvider } from '@mantine/core';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api';
import { ShardPlanControlsBand } from '../components/runs/ShardPlanControlsBand';
import { computeShardTreemapLayout, ShardPlanPreviewModal } from '../components/runs/ShardPlanPreviewModal';
import type { ShardPlanResponse, TableDef } from '../types';

const TABLES: TableDef[] = [
  {
    id: { dataSource: 'pg', schema: 'CORE', name: 'USERS' },
    columns: [],
    primaryKeyColumns: ['ID'],
    foreignKeys: [],
    checkConstraints: [],
  },
  {
    id: { dataSource: 'pg', schema: 'CORE', name: 'ORDERS' },
    columns: [],
    primaryKeyColumns: ['ID'],
    foreignKeys: [],
    checkConstraints: [],
  },
];

const SAMPLE_PLAN: ShardPlanResponse = {
  mode: 'COMPONENT',
  shardCount: 2,
  phase: 'ALL',
  rootTable: 'pg::CORE.USERS',
  totalEstimatedRows: 1000,
  skewRatio: 1.2,
  shards: [
    { shardIndex: 0, tableCount: 1, estimatedRows: 600, weightPct: 60.0, assignedTables: ['CORE.ORDERS'] },
    { shardIndex: 1, tableCount: 1, estimatedRows: 400, weightPct: 40.0, assignedTables: ['CORE.USERS'] },
  ],
  helmValuesYaml: 'shardedJob:\n  enabled: true\n  shardCount: 2\n',
  warnings: ['Project has no pinned referenceDate; ephemerally pinned 2026-01-01.'],
};

describe('ShardPlanControlsBand & ShardPlanPreviewModal', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('computes proportional squarified treemap rectangles and handles zero-row fallback', () => {
    const rects = computeShardTreemapLayout(SAMPLE_PLAN.shards, 600, 200);
    expect(rects).toHaveLength(2);
    const totalArea = rects.reduce((s, r) => s + r.w * r.h, 0);
    expect(totalArea).toBeCloseTo(600 * 200, 1);
    const s0 = rects.find((r) => r.shard.shardIndex === 0)!;
    const s1 = rects.find((r) => r.shard.shardIndex === 1)!;
    expect(s0.w * s0.h).toBeGreaterThan(s1.w * s1.h);

    const zeroRects = computeShardTreemapLayout(
      [
        { shardIndex: 0, tableCount: 0, estimatedRows: 0, weightPct: 0, assignedTables: [] },
        { shardIndex: 1, tableCount: 0, estimatedRows: 0, weightPct: 0, assignedTables: [] },
      ],
      400,
      200
    );
    expect(zeroRects).toHaveLength(2);
    expect(zeroRects[0].w * zeroRects[0].h).toBeCloseTo(40000, 1);
  });

  it('renders treemap SVG, accessible table, warnings, and Helm YAML copy inside ShardPlanPreviewModal', () => {
    render(
      <MantineProvider env="test">
        <ShardPlanPreviewModal opened plan={SAMPLE_PLAN} onClose={vi.fn()} />
      </MantineProvider>
    );

    expect(screen.getByText('Skew 1.20x')).toBeVisible();
    expect(screen.getByText('Mode: COMPONENT')).toBeVisible();
    expect(screen.getByText(/Project has no pinned referenceDate/i)).toBeVisible();
    expect(screen.getByRole('img', { name: /Shard balance treemap across 2 shards/i })).toBeInTheDocument();
    expect(screen.getByRole('table')).toBeVisible();
    expect(screen.getByText('CORE.ORDERS')).toBeVisible();
    expect(screen.getByRole('button', { name: /Copy Helm YAML/i })).toBeEnabled();
  });

  it('expands ShardPlanControlsBand, invokes api.planShards, and opens lazy ShardPlanPreviewModal', async () => {
    const planSpy = vi.spyOn(api, 'planShards').mockResolvedValue(SAMPLE_PLAN);

    render(
      <MantineProvider env="test">
        <ShardPlanControlsBand workspace="shop" tables={TABLES} />
      </MantineProvider>
    );

    fireEvent.click(screen.getByRole('button', { name: /Horizontal Sharding Plan/i }));
    fireEvent.click(screen.getByRole('button', { name: /Preview Shard Plan/i }));

    await waitFor(() => {
      expect(planSpy).toHaveBeenCalledWith(
        'shop',
        expect.objectContaining({ shardCount: 4, mode: 'COMPONENT', phase: 'ALL' })
      );
    });
    expect(await screen.findByText('Horizontal Shard Plan Preview')).toBeVisible();
    expect(await screen.findByText('Skew 1.20x')).toBeVisible();
  });
});
