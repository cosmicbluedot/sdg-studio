import { Paper, Stack } from '@mantine/core';
import type { ReactNode } from 'react';

export interface StudioLedgerTableProps {
  ariaLabel: string;
  isEmpty: boolean;
  toolbar?: ReactNode;
  emptyContent: ReactNode;
  children: ReactNode;
  footer?: ReactNode;
}

/**
 * Unified frameless ledger surface with optional toolbar, accessible scroll region,
 * and calm empty-state strip replacing ad-hoc nested Card + Table combinations.
 */
export function StudioLedgerTable({
  ariaLabel,
  isEmpty,
  toolbar,
  emptyContent,
  children,
  footer,
}: StudioLedgerTableProps) {
  return (
    <Stack gap="xs">
      {toolbar}
      {isEmpty ? (
        <Paper px="sm" py="xs" radius="md" className="sdg-ledger-empty">
          {emptyContent}
        </Paper>
      ) : (
        <section
          // biome-ignore lint/a11y/noNoninteractiveTabindex: Keyboard-scrollable overflow data region (WCAG 2.1.1)
          tabIndex={0}
          aria-label={ariaLabel}
          className="sdg-table-region sdg-ledger-frame"
        >
          {children}
        </section>
      )}
      {footer}
    </Stack>
  );
}
