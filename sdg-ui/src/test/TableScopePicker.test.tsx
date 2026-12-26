import { MantineProvider } from '@mantine/core';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { useState } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api';
import { TableScopePicker } from '../components/TableScopePicker';

function Harness({
  discoveredTables = ['CORE.CUSTOMERS', 'CORE.ORDERS', 'CORE.ORDER_ITEMS', 'FIN.INVOICES'],
  initialSelected = [] as string[],
  jdbcUrl = 'jdbc:postgresql://localhost:5432/app',
  onDiscoverTables = vi.fn().mockResolvedValue(undefined),
}: {
  discoveredTables?: string[];
  initialSelected?: string[];
  jdbcUrl?: string;
  onDiscoverTables?: () => Promise<void>;
}) {
  const [selected, setSelected] = useState<string[]>(initialSelected);
  return (
    <MantineProvider env="test">
      <TableScopePicker
        discoveredTables={discoveredTables}
        selectedTables={selected}
        onChange={setSelected}
        onDiscoverTables={onDiscoverTables}
        discovering={false}
        jdbcUrl={jdbcUrl}
        username="sa"
        password="pw"
        dialect="POSTGRESQL"
        schemas={['CORE']}
      />
    </MantineProvider>
  );
}

describe('TableScopePicker', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('filters tables with wildcards, toggles/selects/deselects/clears, bulk-pastes, and resolves FK dependencies', async () => {
    const resolveSpy = vi
      .spyOn(api, 'resolveTableDependencies')
      .mockResolvedValueOnce({
        selectedTables: ['CORE.ORDERS'],
        allTables: ['CORE.ORDERS', 'CORE.CUSTOMERS', 'CORE.ORDER_ITEMS'],
        addedParents: ['CORE.CUSTOMERS'],
        addedChildren: ['CORE.ORDER_ITEMS'],
        reasons: {
          'CORE.CUSTOMERS': 'Parent of CORE.ORDERS',
          'CORE.ORDER_ITEMS': 'Child of CORE.ORDERS',
        },
      })
      .mockResolvedValueOnce({
        selectedTables: ['CORE.ORDERS'],
        allTables: ['CORE.ORDERS'],
        addedParents: [],
        addedChildren: [],
        reasons: {},
        error: 'Permission denied on metadata',
      });

    render(<Harness />);

    // Wildcard search & select all matching
    const searchInput = screen.getByPlaceholderText(/Search or wildcard/i);
    fireEvent.change(searchInput, { target: { value: 'CORE.ORD*' } });
    fireEvent.click(screen.getByRole('button', { name: /Select matching \(2\)/i }));
    expect(screen.getByText('2 selected')).toBeVisible();

    // Toggle individual row off, then deselect matching, then clear
    fireEvent.click(screen.getByText('CORE.ORDERS'));
    expect(screen.getByText('1 selected')).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: 'Deselect' }));
    expect(screen.getByText('All tables (unfiltered)')).toBeVisible();

    // Switch to Bulk Paste tab: match exact, bare name, and show unmatched badge
    fireEvent.click(screen.getByRole('radio', { name: 'Bulk Paste Table List' }));
    const pasteArea = screen.getByPlaceholderText(/Paste table names/i);
    fireEvent.change(pasteArea, { target: { value: 'CORE.ORDERS, INVOICES, DOES_NOT_EXIST' } });
    expect(screen.getByText('Matched 2 tables')).toBeVisible();
    expect(screen.getByText(/1 not found in catalog: DOES_NOT_EXIST/)).toBeVisible();

    // Replace Selection switches back to browse + selectedOnly
    fireEvent.click(screen.getByRole('button', { name: /Replace Selection \(2\)/i }));
    expect(screen.getByText('2 selected')).toBeVisible();
    // Clear previous wildcard search so expanded parent/child tables are visible
    fireEvent.change(screen.getByPlaceholderText(/Search or wildcard/i), { target: { value: '' } });

    // Auto-include parents & direct children
    fireEvent.click(screen.getByRole('button', { name: /\+ Parents & Direct Children/i }));
    await waitFor(() => expect(resolveSpy).toHaveBeenCalledTimes(1));
    expect(await screen.findByText('Parent FK')).toBeVisible();
    expect(screen.getByText('Child')).toBeVisible();
    expect(screen.getByText(/Parent of CORE\.ORDERS/)).toBeVisible();

    // Trigger error branch on + Required Parents
    fireEvent.click(screen.getByRole('button', { name: /\+ Required Parents/i }));
    await waitFor(() => expect(resolveSpy).toHaveBeenCalledTimes(2));

    // Clear all
    fireEvent.click(screen.getByRole('button', { name: 'Clear' }));
    expect(screen.getByText('All tables (unfiltered)')).toBeVisible();
  });

  it('virtualizes >40 discovered tables without pagination button, toggles via keyboard checkbox, and accepts raw pasted tables', () => {
    const many = Array.from({ length: 125 }, (_, i) => `CORE.TBL_${String(i).padStart(3, '0')}`);
    const { rerender } = render(<Harness discoveredTables={many} />);
    expect(screen.queryByRole('button', { name: /Show .* more/i })).not.toBeInTheDocument();
    // Bounded virtualization renders only initial viewport + overscan rows instead of all 125
    expect(screen.getByRole('checkbox', { name: 'CORE.TBL_000' })).toBeInTheDocument();
    expect(screen.queryByRole('checkbox', { name: 'CORE.TBL_120' })).not.toBeInTheDocument();

    // Keyboard-accessible checkbox role toggles selection
    fireEvent.click(screen.getByRole('checkbox', { name: 'CORE.TBL_000' }));
    expect(screen.getByText('1 selected')).toBeVisible();

    // Empty catalog accepts raw pasted names on merge
    rerender(
      <MantineProvider env="test">
        <TableScopePicker
          discoveredTables={[]}
          selectedTables={[]}
          onChange={vi.fn()}
          onDiscoverTables={vi.fn().mockResolvedValue(undefined)}
          discovering={false}
          jdbcUrl=""
          username=""
          password=""
          schemas={[]}
        />
      </MantineProvider>
    );
    fireEvent.click(screen.getByRole('radio', { name: 'Bulk Paste Table List' }));
    fireEvent.change(screen.getByPlaceholderText(/Paste table names/i), { target: { value: 'RAW_T1\nRAW_T2' } });
    fireEvent.click(screen.getByRole('button', { name: /Add Matched \(2\)/i }));
  });
});
