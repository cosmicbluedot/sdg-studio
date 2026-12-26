import { act, renderHook } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api';
import { useMicroPreview } from '../hooks/useMicroPreview';
import type { MicroPreviewResult, TableConfig } from '../types';

const SAMPLE_RESULT: MicroPreviewResult = {
  focusTable: 'CORE.ORDERS',
  seed: 42,
  durationMs: 11,
  columns: ['ORDER_ID', 'AMOUNT'],
  columnHighlights: [],
  beforeRows: [{ ORDER_ID: 1, AMOUNT: 10 }],
  afterRows: [{ ORDER_ID: 1, AMOUNT: 99 }],
  changedColumns: ['AMOUNT'],
  violations: [],
  assertions: [],
  warnings: [],
};

describe('useMicroPreview', () => {
  beforeEach(() => {
    vi.useFakeTimers();
  });

  afterEach(() => {
    vi.useRealTimers();
    vi.restoreAllMocks();
  });

  it('debounces 250 ms, sends single-table override only, aborts superseded calls, and supports refresh & error state', async () => {
    const spy = vi
      .spyOn(api, 'microPreview')
      .mockResolvedValueOnce(SAMPLE_RESULT)
      .mockRejectedValueOnce(new Error('Preview engine busy'));

    const initialCfg: TableConfig = {
      mode: 'GENERATE',
      rows: 10,
      columns: { AMOUNT: { type: 'RANGE', min: 1, max: 50 } },
    };
    const { result, rerender, unmount } = renderHook(
      ({ tableConfig, enabled }: { tableConfig: TableConfig; enabled: boolean }) =>
        useMicroPreview({
          workspace: 'shop',
          focusTable: 'CORE.ORDERS',
          tableConfig,
          seed: 42,
          rows: 5,
          enabled,
        }),
      { initialProps: { tableConfig: initialCfg, enabled: true } }
    );

    // Rapid edit within 100 ms cancels the first timer before it fires
    act(() => {
      vi.advanceTimersByTime(100);
    });
    expect(spy).not.toHaveBeenCalled();

    const updatedCfg: TableConfig = {
      mode: 'GENERATE',
      rows: 10,
      columns: { AMOUNT: { type: 'RANGE', min: 50, max: 100 } },
    };
    rerender({ tableConfig: updatedCfg, enabled: true });

    await act(async () => {
      await vi.advanceTimersByTimeAsync(250);
    });

    expect(spy).toHaveBeenCalledTimes(1);
    expect(spy).toHaveBeenCalledWith(
      'shop',
      {
        focusTable: 'CORE.ORDERS',
        tableConfigOverride: updatedCfg,
        includeSavedBaseline: true,
        seed: 42,
        rows: 5,
      },
      expect.any(AbortSignal)
    );
    expect(result.current.data?.changedColumns).toEqual(['AMOUNT']);
    expect(result.current.error).toBeNull();

    // Refresh triggers error path cleanly
    act(() => {
      result.current.refresh();
    });
    await act(async () => {
      await vi.advanceTimersByTimeAsync(250);
    });
    expect(result.current.error).toBe('Preview engine busy');

    // Disabling clears pending loading
    rerender({ tableConfig: updatedCfg, enabled: false });
    expect(result.current.loading).toBe(false);
    unmount();
  });
});
