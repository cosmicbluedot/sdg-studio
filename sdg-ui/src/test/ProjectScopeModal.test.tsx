import { useState } from 'react';
import { MantineProvider } from '@mantine/core';
import { fireEvent, render, screen, within } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { ProjectScopeModal } from '../components/modals/ProjectScopeModal';
import type { TableDef } from '../types';

function makeTables(count: number): TableDef[] {
  const schemas = ['BILLING', 'CLAIMS', 'CORE'];
  return Array.from({ length: count }, (_, i) => {
    const schema = schemas[i % schemas.length];
    const name = `TBL_${String(i + 1).padStart(4, '0')}`;
    const fks =
      i === 1
        ? [
            {
              name: 'FK_2_TO_1',
              sourceTable: { dataSource: null, schema, name },
              sourceColumns: ['PARENT_ID'],
              targetTable: { dataSource: null, schema: 'BILLING', name: 'TBL_0001' },
              targetColumns: ['ID'],
              logical: false,
            },
          ]
        : [];
    return {
      id: { dataSource: null, schema, name },
      columns: [],
      primaryKeyColumns: ['ID'],
      foreignKeys: fks,
      checkConstraints: [],
    };
  });
}

describe('ProjectScopeModal (Dual-Pane & Bulk Paste for 1,000+ Tables)', () => {
  it('paginates large catalogs, filters by wildcard, resolves FK parents, and bulk-pastes table lists', async () => {
    const tables = makeTables(180);
    const onSave = vi.fn();

    function Harness() {
      const [draft, setDraft] = useState<string[]>([]);
      return (
        <MantineProvider env="test">
          <ProjectScopeModal
            opened
            tables={tables}
            scopeDraft={draft}
            saving={false}
            onClose={vi.fn()}
            onChange={setDraft}
            onSave={onSave}
          />
        </MantineProvider>
      );
    }

    render(<Harness />);
    const dialog = await screen.findByRole('dialog');

    expect(within(dialog).getByText('180 catalog tables')).toBeVisible();
    expect(within(dialog).getByText('Page 1 of 4')).toBeVisible();

    // Filter with wildcard and add CLAIMS.TBL_0002 (which auto-resolves BILLING.TBL_0001 as FK parent)
    fireEvent.change(within(dialog).getByLabelText(/Filter catalog tables/i), {
      target: { value: 'CLAIMS.*0002' },
    });
    expect(within(dialog).getByText('Available Catalog (1 matching)')).toBeVisible();

    fireEvent.click(within(dialog).getByRole('button', { name: 'Add CLAIMS.TBL_0002 to scope' }));
    expect(within(dialog).getByText('1 Core Project Tables')).toBeVisible();
    expect(within(dialog).getByText('+1 Auto-Resolved FK Parent')).toBeVisible();
    expect(within(dialog).getByText('Auto FK Parent')).toBeVisible();

    // Switch to Bulk Paste Table List and merge matched names (plus verify unmatched warning)
    fireEvent.click(within(dialog).getByText('Bulk Paste Table List'));
    fireEvent.change(within(dialog).getByLabelText('Bulk paste table names'), {
      target: { value: 'CORE.TBL_0003, TBL_0004\nDOES_NOT_EXIST' },
    });
    expect(within(dialog).getByText('Matched 2 tables')).toBeVisible();
    expect(within(dialog).getByText(/1 not found in catalog: DOES_NOT_EXIST/i)).toBeVisible();

    fireEvent.click(within(dialog).getByRole('button', { name: /Merge Matched \(2\)/i }));
    expect(within(dialog).getByText('3 Core Project Tables')).toBeVisible();

    fireEvent.click(within(dialog).getByRole('button', { name: 'Save Project Scope' }));
    expect(onSave).toHaveBeenCalledTimes(1);
  });
});
