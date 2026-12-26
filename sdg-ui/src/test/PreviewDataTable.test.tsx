import { MantineProvider } from '@mantine/core';
import { fireEvent, render, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { PreviewDataTable } from '../components/preview/PreviewDataTable';
import type { PreviewViolation } from '../types';
import * as previewHelpers from '../utils/previewTableHelpers';

describe('PreviewDataTable', () => {
  const writeTextMock = vi.fn().mockResolvedValue(undefined);

  beforeEach(() => {
    writeTextMock.mockClear();
    Object.defineProperty(navigator, 'clipboard', {
      configurable: true,
      value: { writeText: writeTextMock },
    });
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('defers JSON/CSV serialization until click (lazy copy) and preserves native table role', () => {
    const jsonSpy = vi.spyOn(previewHelpers, 'serializeRowsToJson');
    const csvSpy = vi.spyOn(previewHelpers, 'serializeRowsToCsv');

    render(
      <MantineProvider env="test">
        <PreviewDataTable
          ariaLabel="Small table"
          columns={['ID', 'NAME']}
          rows={[
            { ID: 1, NAME: 'Alice' },
            { ID: 2, NAME: 'Bob' },
          ]}
          showCopyActions
        />
      </MantineProvider>
    );

    expect(screen.getByRole('table')).toBeInTheDocument();
    expect(screen.getByRole('table')).toHaveAttribute('aria-rowcount', '3');
    expect(screen.getByRole('table')).toHaveAttribute('aria-colcount', '2');
    // Zero serialization on initial render
    expect(jsonSpy).not.toHaveBeenCalled();
    expect(csvSpy).not.toHaveBeenCalled();

    fireEvent.click(screen.getByRole('button', { name: 'Copy JSON' }));
    expect(jsonSpy).toHaveBeenCalledTimes(1);
    expect(writeTextMock).toHaveBeenCalledWith(expect.stringContaining('"Alice"'));
    expect(screen.getByRole('button', { name: 'Copied JSON' })).toBeInTheDocument();

    fireEvent.click(screen.getByRole('button', { name: 'Copy CSV' }));
    expect(csvSpy).toHaveBeenCalledTimes(1);
    expect(writeTextMock).toHaveBeenCalledWith('ID,NAME\n1,Alice\n2,Bob');
    expect(screen.getByRole('button', { name: 'Copied CSV' })).toBeInTheDocument();
  });

  it('virtualizes >50 rows with hidden presentation spacers and supports 2D arrow-key roving focus + Cmd/Ctrl+C active-cell copy', () => {
    const rows = Array.from({ length: 80 }, (_, i) => ({
      ID: i + 1,
      CODE: `CODE-${i}`,
    }));

    const { container } = render(
      <MantineProvider env="test">
        <PreviewDataTable ariaLabel="Large table" columns={['ID', 'CODE']} rows={rows} maxHeight={160} />
      </MantineProvider>
    );

    const table = screen.getByRole('table');
    expect(table).toHaveAttribute('aria-rowcount', '81');
    expect(table).toHaveAttribute('aria-colcount', '2');

    // Bottom spacer should have aria-hidden="true" and role="presentation"
    const spacers = container.querySelectorAll('tr[aria-hidden="true"][role="presentation"]');
    expect(spacers.length).toBeGreaterThanOrEqual(1);

    // First cell has roving tabIndex=0
    const cell00 = container.querySelector<HTMLElement>('[data-cell-row="0"][data-cell-col="0"]')!;
    expect(cell00).toHaveAttribute('tabindex', '0');
    cell00.focus();

    // Move right to (0, 1) then down to (1, 1)
    fireEvent.keyDown(cell00, { key: 'ArrowRight' });
    const cell01 = container.querySelector<HTMLElement>('[data-cell-row="0"][data-cell-col="1"]')!;
    expect(document.activeElement).toBe(cell01);
    expect(cell01).toHaveAttribute('tabindex', '0');

    fireEvent.keyDown(cell01, { key: 'ArrowDown' });
    const cell11 = container.querySelector<HTMLElement>('[data-cell-row="1"][data-cell-col="1"]')!;
    expect(document.activeElement).toBe(cell11);

    // Ctrl+C copies active cell text
    fireEvent.keyDown(cell11, { key: 'c', ctrlKey: true });
    expect(writeTextMock).toHaveBeenCalledWith('CODE-1');

    // Ctrl+End jumps to final row (79, 1) across virtual boundary and keeps focus
    fireEvent.keyDown(cell11, { key: 'End', ctrlKey: true });
    const cellLast = container.querySelector<HTMLElement>('[data-cell-row="79"][data-cell-col="1"]')!;
    expect(cellLast).toBeInTheDocument();
    expect(document.activeElement).toBe(cellLast);
  });

  it('highlights violating cells with aria-invalid and triggers onViolationClick', () => {
    const violation: PreviewViolation = {
      table: 'ORDERS',
      rowIndex: 0,
      column: 'AMOUNT',
      ruleId: 'positive_amount',
      ruleKind: 'ROW_INVARIANT',
      message: 'AMOUNT must be > 0',
      fkParentTable: 'CUSTOMERS',
      fkParentRowIndex: 0,
    };
    const onViolationClick = vi.fn();

    const { container } = render(
      <MantineProvider env="test">
        <PreviewDataTable
          ariaLabel="Violations table"
          columns={['ID', 'AMOUNT']}
          rows={[
            { ID: 1, AMOUNT: -5 },
            { ID: 2, AMOUNT: 42 },
          ]}
          violations={[violation]}
          highlightedRows={new Set([0])}
          onViolationClick={onViolationClick}
        />
      </MantineProvider>
    );

    const badCell = container.querySelector<HTMLElement>('[data-cell-row="0"][data-cell-col="1"]')!;
    expect(badCell).toHaveAttribute('aria-invalid', 'true');
    const badRow = badCell.closest('tr')!;
    expect(badRow).toHaveAttribute('data-row-highlighted', 'true');

    fireEvent.click(badCell);
    expect(onViolationClick).toHaveBeenCalledWith(violation);
  });
});
