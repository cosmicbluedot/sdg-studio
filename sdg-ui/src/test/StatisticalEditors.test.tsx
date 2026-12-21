import { useState } from 'react';
import { MantineProvider } from '@mantine/core';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api';
import { CurvePreviewChart, DriftPreviewChart, ScatterPreviewChart } from '../components/CurvePreviewChart';
import { NumericCurveEditor, SeasonalDateEditor } from '../components/StatisticalRangeEditor';
import type { ColumnDef, ColumnRuleConfig } from '../types';

const DECIMAL_COL: ColumnDef = {
  name: 'AMOUNT',
  rawSqlType: 'DECIMAL(12,2)',
  logicalType: 'DECIMAL',
  length: null,
  precision: 12,
  scale: 2,
  nullable: false,
  defaultExpression: null,
  identity: false,
  computed: false,
  temporal: false,
};

const DATE_COL: ColumnDef = {
  name: 'CREATED_AT',
  rawSqlType: 'DATE',
  logicalType: 'DATE',
  length: null,
  precision: null,
  scale: null,
  nullable: false,
  defaultExpression: null,
  identity: false,
  computed: false,
  temporal: false,
};

function NumericHarness({ initialRule }: { initialRule: ColumnRuleConfig }) {
  const [rule, setRule] = useState(initialRule);
  return (
    <MantineProvider env="test">
      <NumericCurveEditor col={DECIMAL_COL} rule={rule} onPatch={(p) => setRule((r) => ({ ...r, ...p }))} />
      <pre data-testid="num-rule">{JSON.stringify(rule)}</pre>
    </MantineProvider>
  );
}

function SeasonalHarness({ initialRule }: { initialRule: ColumnRuleConfig }) {
  const [rule, setRule] = useState(initialRule);
  return (
    <MantineProvider env="test">
      <SeasonalDateEditor col={DATE_COL} rule={rule} onPatch={(p) => setRule((r) => ({ ...r, ...p }))} />
      <pre data-testid="date-rule">{JSON.stringify(rule)}</pre>
    </MantineProvider>
  );
}

describe('StatisticalRangeEditor (NumericCurveEditor & SeasonalDateEditor)', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('switches across all numeric distributions, presets, empirical breakpoints, fit-from-samples, and What-If overlay', async () => {
    vi.spyOn(api, 'previewCurve').mockResolvedValue({
      distribution: 'NORMAL',
      temporal: false,
      points: [
        { x: 0, label: '0', density: 0.2 },
        { x: 500, label: '500', density: 1.0 },
        { x: 1000, label: '1k', density: 0.2 },
      ],
      samples: ['420.5', '512.1'],
      summary: { min: 0, p10: 150, median: 500, p90: 850, max: 1000, mean: 500, stdDev: 180, zeroRate: 0.15 },
    });
    const fitSpy = vi.spyOn(api, 'fitSamples').mockResolvedValue({
      recommendedDistribution: 'LOG_NORMAL',
      fitScorePct: 94.2,
      ksDistance: 0.04,
      explanation: 'Right-skewed positive values',
      suggestedRule: { distribution: 'LOG_NORMAL', min: 10, max: 500, median: 60, p10: 25, p90: 210 },
    });

    render(<NumericHarness initialRule={{ type: 'RANGE', min: 0, max: 1000, distribution: 'UNIFORM' }} />);

    const curveSelect = screen.getByRole('textbox', { name: /Value Shape/i });

    // NORMAL + Advanced Mean/StdDev
    fireEvent.click(curveSelect);
    fireEvent.click(screen.getByRole('option', { name: /Bell Curve \(Normal\)/i }));
    expect(screen.getByLabelText(/Typical \(Median\)/i)).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: /Advanced: Mean & Std Dev/i }));
    expect(screen.getByLabelText(/Mean \(optional\)/i)).toBeInTheDocument();

    // POISSON & NEGATIVE_BINOMIAL
    fireEvent.click(curveSelect);
    fireEvent.click(screen.getByRole('option', { name: /Spiky Counts \(Negative Binomial\)/i }));
    expect(screen.getByLabelText(/Spikiness \/ Dispersion/i)).toBeVisible();

    // BETA + presets
    fireEvent.click(curveSelect);
    fireEvent.click(screen.getByRole('option', { name: /Bounded \/ Left-Skewed \(Beta\)/i }));
    fireEvent.click(screen.getByRole('button', { name: /Left-Skewed/i }));
    fireEvent.click(screen.getByRole('button', { name: /Right-Skewed/i }));
    fireEvent.click(screen.getByRole('button', { name: /U-Shaped/i }));
    expect(screen.getByTestId('num-rule').textContent).toContain('"alpha":0.5');

    // PARETO + preset
    fireEvent.click(curveSelect);
    fireEvent.click(screen.getByRole('option', { name: /80\/20 Power Law/i }));
    fireEvent.click(screen.getByRole('button', { name: /80\/20 Preset/i }));
    expect(screen.getByTestId('num-rule').textContent).toContain('1.16');

    // EMPIRICAL + bimodal/skewed presets + add & remove breakpoint
    fireEvent.click(curveSelect);
    fireEvent.click(screen.getByRole('option', { name: /Real-World Curve \(Empirical\)/i }));
    fireEvent.click(screen.getByRole('button', { name: 'Two-Peak Example' }));
    fireEvent.click(screen.getByRole('button', { name: 'Add Breakpoint' }));
    fireEvent.click(screen.getByRole('button', { name: 'Remove percentile row 1' }));

    // Fit from pasted samples (validation error then success)
    fireEvent.click(screen.getByRole('button', { name: /Fit from Pasted Numbers/i }));
    const sampleBox = screen.getByLabelText(/Paste sample numbers/i);
    fireEvent.change(sampleBox, { target: { value: '1, 2' } });
    fireEvent.click(screen.getByText('Auto-Fit Curve'));
    expect(await screen.findByText(/Paste at least 3 numbers/i)).toBeInTheDocument();

    fireEvent.change(sampleBox, { target: { value: '42, 48, 55, 72, 145, 290' } });
    fireEvent.click(screen.getByText('Auto-Fit Curve'));
    await waitFor(() => expect(fitSpy).toHaveBeenCalledTimes(1));
    expect(await screen.findByText(/Picked LOG_NORMAL \(94\.2% match\)/)).toBeInTheDocument();

    // What-If Stress Test Overlay
    fireEvent.click(screen.getByRole('button', { name: 'What-If / Stress Test Overlay' }));
    fireEvent.click(screen.getByLabelText(/Apply non-destructive What-If shock/i));
    expect(screen.getByLabelText(/Shift Median/i)).toBeInTheDocument();
    expect(screen.getByText('ON')).toBeInTheDocument();
  });

  it('edits seasonal date presets, custom weights, and anomaly windows', () => {
    vi.spyOn(api, 'previewCurve').mockResolvedValue({
      distribution: 'SEASONAL',
      temporal: true,
      points: [{ x: 0, label: 'Jan', density: 0.8 }],
      samples: ['2025-11-25'],
      summary: null,
    });

    render(<SeasonalHarness initialRule={{ type: 'RANGE', startDate: '2025-01-01', endDate: '2025-12-31' }} />);

    // Switch to SEASONAL
    fireEvent.click(screen.getByRole('textbox', { name: /Date Distribution/i }));
    fireEvent.click(screen.getByRole('option', { name: /Seasonal Pattern/i }));

    // Change preset
    fireEvent.click(screen.getByRole('textbox', { name: 'Seasonal Preset' }));
    fireEvent.click(screen.getByRole('option', { name: /Q4 Retail Holiday Spike/i }));

    // Expand weekday & month weights
    fireEvent.click(screen.getByRole('button', { name: /Custom Weekday & Month Weights/i }));
    expect(screen.getByText(/Day-of-Week Relative Weights/i)).toBeInTheDocument();

    // Add, edit, and remove anomaly window
    fireEvent.click(screen.getByRole('button', { name: /Add Window/i }));
    const labelInput = screen.getByDisplayValue('Holiday Surge');
    fireEvent.change(labelInput, { target: { value: 'Black Friday' } });
    expect(screen.getByTestId('date-rule').textContent).toContain('Black Friday');
    fireEvent.click(screen.getByRole('button', { name: 'Remove anomaly window 1' }));
    expect(screen.queryByDisplayValue('Black Friday')).not.toBeInTheDocument();

    // Toggle business days switch
    fireEvent.click(screen.getByLabelText(/Business days only/i));
  });
});

describe('CurvePreviewChart, ScatterPreviewChart, and DriftPreviewChart', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('renders numeric CurvePreviewChart with summary, zero-rate badge, and handles errors + retry', async () => {
    const spy = vi
      .spyOn(api, 'previewCurve')
      .mockRejectedValueOnce(new Error('Please sign in'))
      .mockResolvedValueOnce({
        distribution: 'LOG_NORMAL',
        temporal: false,
        points: [
          { x: 0, label: '0', density: 0.2 },
          { x: 1500000, label: '1.5M', density: 0.9 },
        ],
        samples: ['25000', '1200000'],
        summary: {
          min: 0,
          p10: 15000,
          median: 120000,
          p90: 1500000,
          max: 2000000,
          mean: 300000,
          stdDev: 400000,
          zeroRate: 0.25,
        },
      });

    render(
      <MantineProvider env="test">
        <CurvePreviewChart
          logicalType="DECIMAL"
          min={0}
          max={2000000}
          rule={{ type: 'RANGE', distribution: 'LOG_NORMAL' }}
        />
      </MantineProvider>
    );

    expect(await screen.findByText(/refresh the page to sign in again/i, {}, { timeout: 2000 })).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: 'Retry' }));
    await waitFor(() => expect(spy).toHaveBeenCalledTimes(2), { timeout: 2000 });
    expect(await screen.findByText('25% exact 0')).toBeVisible();
    expect(screen.getAllByText('1.5M').length).toBeGreaterThanOrEqual(1);
  });

  it('renders ScatterPreviewChart and DriftPreviewChart for both success and error states', async () => {
    vi.spyOn(api, 'previewScatter')
      .mockResolvedValueOnce({
        points: [
          { x: 10, y: 20 },
          { x: 30, y: 5 },
        ],
        targetR: -0.75,
        observedR: -0.72,
      })
      .mockRejectedValueOnce(new Error('Scatter down'));

    vi.spyOn(api, 'previewDrift')
      .mockResolvedValueOnce({
        min: 0,
        max: 1000,
        start: 500,
        paths: [
          [500, 520, 540],
          [500, 480, 490],
        ],
      })
      .mockRejectedValueOnce(new Error('Drift down'));

    render(
      <MantineProvider env="test">
        <ScatterPreviewChart labelX="SCORE" labelY="RATE" r={-0.75} tailDegreesOfFreedom={4} />
        <ScatterPreviewChart labelX="A" labelY="B" r={0.05} />
        <DriftPreviewChart columnName="BALANCE" autocorrelation={1.0} min={0} max={1000} start={500} />
        <DriftPreviewChart columnName="MRR" autocorrelation={0.8} />
      </MantineProvider>
    );

    expect(await screen.findByText(/Student-t \(df=4\)/)).toBeVisible();
    expect(await screen.findByText(/sample -0\.72/, {}, { timeout: 2000 })).toBeVisible();
    expect(await screen.findByText(/Preview unavailable: Scatter down/, {}, { timeout: 2000 })).toBeVisible();
    expect(await screen.findByText('Random Walk')).toBeVisible();
    expect(await screen.findByText(/Preview unavailable: Drift down/, {}, { timeout: 2000 })).toBeVisible();
  });
});
