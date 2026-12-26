import { MantineProvider } from '@mantine/core';
import { fireEvent, render, screen, within } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { FidelityHistogramPanel } from '../components/runs/FidelityHistogramPanel';
import type { CategoricalFidelity, ColumnFidelity } from '../types';

const SAMPLE_CURVE: ColumnFidelity = {
  table: 'CORE.ORDERS',
  column: 'AMOUNT',
  distribution: 'LOG_NORMAL',
  sampleCount: 1000,
  targetMedian: 50,
  observedMedian: 51,
  targetP10: 15,
  observedP10: 16,
  targetP90: 175,
  observedP90: 178,
  ksDistance: 0.025,
  fidelityScorePct: 97.5,
  status: 'PASS',
  binMin: 0,
  binMax: 250,
  targetBins: Array.from({ length: 32 }, (_, i) => Number(Math.exp(-i / 10).toFixed(3))),
  observedBins: Array.from({ length: 32 }, (_, i) => Number((Math.exp(-i / 10) * 0.95).toFixed(3))),
};

const SAMPLE_CATEGORICAL: CategoricalFidelity = {
  table: 'CORE.ORDERS',
  column: 'STATUS',
  sampleCount: 1000,
  totalVariationDistance: 0.018,
  fidelityScorePct: 98.2,
  status: 'PASS',
  topExpected: 'OPEN (60%)',
  topObserved: 'OPEN (59%)',
  shares: [
    { label: 'OPEN', expectedPct: 60, observedPct: 59 },
    { label: 'CLOSED', expectedPct: 30, observedPct: 31 },
    { label: '__OTHER__', expectedPct: 10, observedPct: 10 },
  ],
};

describe('FidelityHistogramPanel', () => {
  it('renders 32-bin SVG histogram, focusable P10/Median/P90 markers, data table toggle, and Column Inspector trigger', () => {
    const onInspect = vi.fn();

    render(
      <MantineProvider env="test">
        <FidelityHistogramPanel curve={SAMPLE_CURVE} onOpenColumnInspector={onInspect} />
      </MantineProvider>
    );

    expect(screen.getByText('KS 0.025')).toBeVisible();
    const svg = screen.getByRole('img', { name: /32-bin Target vs Actual histogram/i });
    expect(svg.querySelectorAll('rect')).toHaveLength(32);
    expect(svg.querySelectorAll('path')).toHaveLength(1);

    const medianMarker = screen.getByRole('button', { name: /Median marker/i });
    fireEvent.focus(medianMarker);
    expect(screen.getByText('Median: Target 50 vs Actual 51')).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: /View Data Table/i }));
    expect(screen.getByRole('table')).toBeVisible();
    expect(screen.getByText('Target Density')).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: /Open Column Inspector/i }));
    expect(onInspect).toHaveBeenCalledWith('CORE.ORDERS', 'AMOUNT');
  });

  it('renders categorical shares SVG bar chart, TVD badge, and category table', () => {
    const onInspect = vi.fn();

    render(
      <MantineProvider env="test">
        <FidelityHistogramPanel categorical={SAMPLE_CATEGORICAL} onOpenColumnInspector={onInspect} />
      </MantineProvider>
    );

    expect(screen.getByText('TVD 0.018')).toBeVisible();
    const svg = screen.getByRole('img', { name: /Category shares for CORE\.ORDERS\.STATUS/i });
    expect(svg.querySelectorAll('rect')).toHaveLength(6);

    fireEvent.click(screen.getByRole('button', { name: /View Data Table/i }));
    const table = screen.getByRole('table');
    expect(within(table).getByText('CLOSED')).toBeVisible();
    expect(within(table).getByText('31.0%')).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: /Open Column Inspector/i }));
    expect(onInspect).toHaveBeenCalledWith('CORE.ORDERS', 'STATUS');
  });
});
