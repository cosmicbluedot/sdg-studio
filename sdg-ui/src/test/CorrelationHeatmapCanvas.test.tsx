import { MantineProvider } from '@mantine/core';
import { fireEvent, render, screen, within } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { CorrelationHeatmapCanvas } from '../components/charts/CorrelationHeatmapCanvas';
import { ProfilerResultsPreview } from '../components/modals/profiler/ProfilerResultsPreview';
import { RunQualityFidelitySection } from '../components/runs/RunQualityFidelitySection';
import type { CorrelationFidelity, ProfileApplyOptions, ProfileResponse } from '../types';

function mockCanvas2d() {
  const ctx = {
    setTransform: vi.fn(),
    clearRect: vi.fn(),
    fillRect: vi.fn(),
    strokeRect: vi.fn(),
    fillText: vi.fn(),
    font: '',
    textBaseline: 'alphabetic',
    textAlign: 'start',
    fillStyle: '',
    strokeStyle: '',
    lineWidth: 1,
  };
  vi.spyOn(HTMLCanvasElement.prototype, 'getContext').mockReturnValue(ctx as unknown as CanvasRenderingContext2D);
  return ctx;
}

const SAMPLE_CORRELATIONS: CorrelationFidelity[] = [
  {
    table: 'CORE.ORDERS',
    ruleName: 'AMT_QTY',
    columnA: 'AMT',
    columnB: 'QTY',
    pairCount: 500,
    targetR: 0.75,
    observedR: 0.74,
    fidelityScorePct: 98.5,
    status: 'PASS',
    tailDegreesOfFreedom: 4,
    observedJointTailPct: 7.2,
  },
  {
    table: 'CORE.ORDERS',
    ruleName: 'AMT_DISC',
    columnA: 'AMT',
    columnB: 'DISC',
    pairCount: 500,
    targetR: -0.45,
    observedR: -0.42,
    fidelityScorePct: 96.0,
    status: 'PASS',
  },
];

describe('CorrelationHeatmapCanvas, SW2 Fidelity & JoinSketch UI', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('draws HiDPI canvas, navigates cells via keyboard and pointer, and toggles Accessible Matrix Table', () => {
    const ctx = mockCanvas2d();
    render(
      <MantineProvider env="test">
        <CorrelationHeatmapCanvas correlations={SAMPLE_CORRELATIONS} />
      </MantineProvider>
    );

    const canvas = screen.getByRole('img', { name: /Correlation heatmap for CORE\.ORDERS/i });
    expect(canvas).toBeVisible();
    expect(ctx.setTransform).toHaveBeenCalled();
    expect(ctx.fillRect).toHaveBeenCalled();
    expect(ctx.fillText).toHaveBeenCalled();

    const readout = screen.getByTestId('correlation-heatmap-readout');
    expect(readout).toHaveTextContent(/AMT ↔ DISC: observed r = -0\.42, target r = -0\.45/);

    // ArrowRight moves to (row 0, col 2) -> AMT <-> QTY
    fireEvent.keyDown(canvas, { key: 'ArrowRight' });
    expect(readout).toHaveTextContent(/AMT ↔ QTY: observed r = 0\.74, target r = 0\.75.*Student-t df=4/);

    // Home returns to (row 0, col 0) -> diagonal
    fireEvent.keyDown(canvas, { key: 'Home' });
    expect(readout).toHaveTextContent(/AMT ↔ AMT: diagonal self-correlation r = 1\.00/);

    // Pointer click hit-testing inside cell (row=1, col=2 => DISC <-> QTY unlinked)
    vi.spyOn(canvas, 'getBoundingClientRect').mockReturnValue({
      left: 0,
      top: 0,
      width: 286,
      height: 250,
      right: 286,
      bottom: 250,
      x: 0,
      y: 0,
      toJSON: () => ({}),
    });
    // LABEL_LEFT_PX=96, LABEL_TOP_PX=42, cellSize=58 -> col 2 = 96 + 2*58 + 10 = 222, row 1 = 42 + 1*58 + 10 = 110
    fireEvent.click(canvas, { clientX: 222, clientY: 110 });
    expect(readout).toHaveTextContent(/DISC ↔ QTY: no linked correlation configured/);

    // Toggle Accessible Matrix Table
    const toggleBtn = screen.getByRole('button', { name: 'Show Accessible Matrix Table' });
    fireEvent.click(toggleBtn);
    expect(toggleBtn).toHaveAttribute('aria-pressed', 'true');

    const table = screen.getByRole('table', { name: 'Accessible correlation matrix for CORE.ORDERS' });
    expect(table).toBeVisible();
    expect(within(table).getAllByText('1.00')).toHaveLength(3);
    expect(within(table).getAllByText('-0.42').length).toBeGreaterThanOrEqual(1);

    fireEvent.click(screen.getByRole('button', { name: 'Show Heatmap Canvas' }));
    expect(screen.getByRole('img', { name: /Correlation heatmap for CORE\.ORDERS/i })).toBeVisible();
  });

  it('renders SW2 multivariate fidelity (PASS and SKIPPED < 2 numeric cols) inside RunQualityFidelitySection', () => {
    mockCanvas2d();
    render(
      <MantineProvider env="test">
        <RunQualityFidelitySection
          runId="run-sw2-1"
          fidelity={{
            overallScorePct: 95.5,
            columnCurves: [],
            correlations: SAMPLE_CORRELATIONS,
            multivariateFidelity: [
              {
                table: 'CORE.ORDERS',
                columns: ['AMT', 'QTY', 'DISC'],
                sampleCount: 1000,
                referenceCount: 1000,
                projectionCount: 64,
                sw2Distance: 0.0842,
                fidelityScorePct: 96.2,
                status: 'PASS',
              },
              {
                table: 'CORE.CODES',
                columns: ['CODE'],
                sampleCount: 200,
                referenceCount: 0,
                projectionCount: 64,
                sw2Distance: 0,
                fidelityScorePct: 100,
                status: 'SKIPPED',
              },
            ],
            diagnostics: [],
          }}
        />
      </MantineProvider>
    );

    expect(screen.getByTestId('correlation-heatmap-panel')).toBeVisible();
    const sw2Table = screen.getByRole('table', { name: 'Sliced Wasserstein multivariate fidelity' });
    expect(sw2Table).toBeVisible();
    expect(within(sw2Table).getByText('0.0842')).toBeVisible();
    expect(within(sw2Table).getByText('AMT, QTY, DISC (64 proj)')).toBeVisible();
    expect(within(sw2Table).getByText('< 2 numeric columns; skipped SW₂')).toBeVisible();
    expect(within(sw2Table).getByText('Skipped')).toBeVisible();
  });

  it('renders JoinSketchEstimate summaries in ProfilerResultsPreview', () => {
    const profileRes: ProfileResponse = {
      saved: false,
      profile: {
        schemaVersion: 1,
        generatedAt: '2026-12-27T00:00:00Z',
        sourceKind: 'JDBC',
        dialect: 'POSTGRESQL',
        privacy: {
          differentialPrivacyEnabled: true,
          epsilon: 2,
          kAnonymityThreshold: 5,
          maxEnumCardinality: 25,
          maxSampleRowsPerTable: 5000,
          suppressPiiHistograms: true,
          seed: 42,
        },
        tables: [
          {
            table: 'CORE.ORDERS',
            rowCount: 1000,
            profiledRows: 1000,
            columns: [],
            correlations: [],
            nullGroups: [],
            cardinalities: [],
            categoricalDeps: [],
            timeSeries: [],
            joinSketches: [
              {
                parentTable: 'CORE.CUSTOMERS',
                fkColumns: ['CUSTOMER_ID'],
                distinctChildFkValues: 240,
                distinctParentPkValues: 250,
                nullFkCount: 5,
                matchedChildRowRatio: 0.995,
                fanoutP50: 3.0,
                fanoutP95: 9.0,
                fanoutMax: 18.0,
              },
            ],
          },
        ],
        piiFindings: [],
        notes: [],
      },
      applyResult: {
        updatedConfig: {
          name: 'demo',
          dialect: 'POSTGRESQL',
          seed: 42,
          defaultRows: 100,
          edgeCaseRate: 0,
          chunkCommitSize: 1000,
          ddlFiles: [],
          tables: {},
        },
        countsByKind: {},
        appliedSummaries: [],
        remainingIssues: [],
      },
    };
    const opts: ProfileApplyOptions = {
      applyCurves: true,
      applyCategories: true,
      applyNullRates: true,
      applySeasonality: true,
      applyCorrelations: true,
      applyNullGroups: true,
      applyCardinalities: true,
      applyCategoricalDeps: true,
      applyTimeSeries: true,
      applyAutoPii: true,
      applyMaskingPolicy: true,
      overwriteExisting: false,
    };

    render(
      <MantineProvider env="test">
        <ProfilerResultsPreview
          result={profileRes}
          options={opts}
          optionsDirty={false}
          onUpdateOption={vi.fn()}
          onResetResult={vi.fn()}
        />
      </MantineProvider>
    );

    expect(screen.getByText('1 join sketch')).toBeVisible();
    fireEvent.click(screen.getByText('CORE.ORDERS'));
    expect(
      screen.getByText(/Join CUSTOMER_ID → CORE\.CUSTOMERS: match 99\.5%, fanout p50\/p95\/max = 3\.0\/9\.0\/18\.0/)
    ).toBeInTheDocument();
  });
});
