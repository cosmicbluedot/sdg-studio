import { Button, MantineProvider, Table, Text } from '@mantine/core';
import { fireEvent, render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import {
  StudioConfirmModal,
  StudioDisclosureBand,
  StudioDrawer,
  StudioLedgerTable,
  StudioPageHeader,
} from '../components/ui';

describe('Studio Surface Grammar Primitives', () => {
  it('renders StudioPageHeader with title, workspace pill, subtitle, and actions', () => {
    render(
      <MantineProvider env="test">
        <StudioPageHeader
          title="Copy & Mask"
          workspace="erp-demo"
          subtitle="Stream masked data safely"
          actions={<Button size="xs">Launch</Button>}
        />
      </MantineProvider>
    );
    expect(screen.getByRole('heading', { name: /Copy & Mask/i })).toBeVisible();
    expect(screen.getByText('erp-demo')).toBeVisible();
    expect(screen.getByText('Stream masked data safely')).toBeVisible();
    expect(screen.getByRole('button', { name: 'Launch' })).toBeVisible();
  });

  it('renders StudioDrawer with sticky header, body, pinned footer, and close action', () => {
    const onClose = vi.fn();
    render(
      <MantineProvider env="test">
        <StudioDrawer
          opened
          onClose={onClose}
          tier="medium"
          title="New Column Template"
          subtitle="Reusable masking rule"
          footer={<Button size="xs">Create</Button>}
        >
          <Text>Drawer body content</Text>
        </StudioDrawer>
      </MantineProvider>
    );
    expect(screen.getByRole('dialog')).toBeVisible();
    expect(screen.getByText('New Column Template')).toBeVisible();
    expect(screen.getByText('Drawer body content')).toBeVisible();
    expect(screen.getByRole('button', { name: 'Create' })).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: 'Close drawer' }));
    expect(onClose).toHaveBeenCalledTimes(1);
  });

  it('renders StudioConfirmModal and invokes confirm/cancel callbacks', () => {
    const onClose = vi.fn();
    const onConfirm = vi.fn();
    render(
      <MantineProvider env="test">
        <StudioConfirmModal
          opened
          onClose={onClose}
          onConfirm={onConfirm}
          title="Confirm Target Rollback"
          description="Deletes 3,500 rows in reverse FK order."
          confirmLabel="Rollback Now"
        />
      </MantineProvider>
    );
    expect(screen.getByText('Confirm Target Rollback')).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: 'Rollback Now' }));
    expect(onConfirm).toHaveBeenCalledTimes(1);
    fireEvent.click(screen.getByRole('button', { name: 'Cancel' }));
    expect(onClose).toHaveBeenCalledTimes(1);
  });

  it('toggles StudioDisclosureBand with aria-expanded and summary text', () => {
    render(
      <MantineProvider env="test">
        <StudioDisclosureBand title="Engine & Tuning" summary="4x workers · 2,000 batch">
          <Text>Advanced knobs</Text>
        </StudioDisclosureBand>
      </MantineProvider>
    );
    const trigger = screen.getByRole('button', { name: /Engine & Tuning/i });
    expect(trigger).toHaveAttribute('aria-expanded', 'false');
    expect(screen.getByText('4x workers · 2,000 batch')).toBeVisible();
    fireEvent.click(trigger);
    expect(trigger).toHaveAttribute('aria-expanded', 'true');
  });

  it('renders StudioLedgerTable in empty and populated states', () => {
    const { rerender } = render(
      <MantineProvider env="test">
        <StudioLedgerTable ariaLabel="Templates list" isEmpty emptyContent={<Text>No templates yet</Text>}>
          <Table />
        </StudioLedgerTable>
      </MantineProvider>
    );
    expect(screen.getByText('No templates yet')).toBeVisible();

    rerender(
      <MantineProvider env="test">
        <StudioLedgerTable ariaLabel="Templates list" isEmpty={false} emptyContent={<Text>No templates yet</Text>}>
          <Table>
            <Table.Tbody>
              <Table.Tr>
                <Table.Td>luhn_card</Table.Td>
              </Table.Tr>
            </Table.Tbody>
          </Table>
        </StudioLedgerTable>
      </MantineProvider>
    );
    expect(screen.getByRole('region', { name: 'Templates list' })).toBeVisible();
    expect(screen.getByText('luhn_card')).toBeVisible();
  });
});
