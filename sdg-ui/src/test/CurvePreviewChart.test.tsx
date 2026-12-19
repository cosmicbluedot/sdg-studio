import { MantineProvider } from '@mantine/core';
import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api';
import { CurvePreviewChart } from '../components/CurvePreviewChart';

describe('CurvePreviewChart', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('collapses dynamic #fk date bounds without calling preview-curve until clicked', async () => {
    const spy = vi.spyOn(api, 'previewCurve').mockResolvedValue({
      distribution: 'UNIFORM',
      temporal: true,
      points: [
        { x: 0, label: 'Day 1', density: 0.5 },
        { x: 1, label: 'Day 30', density: 0.5 },
      ],
      samples: ['2026-01-05'],
      summary: { min: 0, p10: 3, median: 15, p90: 27, max: 30, mean: 15, stdDev: 8.6, zeroRate: 0 },
    });

    const user = userEvent.setup();
    render(
      <MantineProvider>
        <CurvePreviewChart
          logicalType="DATE"
          rule={{
            startDate: "#fk['plan_id']['eff_date']",
            endDate: "#fk['plan_id']['exp_date']",
            businessDaysOnly: true,
          }}
        />
      </MantineProvider>
    );

    expect(screen.getByText(/Relative range evaluated per row/i)).toBeInTheDocument();
    expect(screen.getByText('plan_id.eff_date')).toBeInTheDocument();
    expect(screen.getByText('plan_id.exp_date')).toBeInTheDocument();
    expect(screen.getByText(/weekdays only/i)).toBeInTheDocument();

    // Wait past debounce window — should NOT have fetched
    await new Promise((r) => setTimeout(r, 260));
    expect(spy).not.toHaveBeenCalled();

    await user.click(screen.getByRole('button', { name: 'Preview shape' }));
    await waitFor(() => {
      expect(spy).toHaveBeenCalledTimes(1);
    });
  });
});
