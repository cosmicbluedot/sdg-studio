import { MantineProvider } from '@mantine/core';
import { render, screen } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { BrandMark } from '../components/ui/BrandMark';
import { EmptyState } from '../components/ui/EmptyState';
import { formatSqlType } from '../utils/sqlTypeFormat';

describe('formatSqlType', () => {
  it('normalizes spacing without duplicating length when rawSqlType already includes parentheses', () => {
    expect(formatSqlType({ rawSqlType: 'VARCHAR (16)', length: 16 })).toBe('VARCHAR(16)');
    expect(formatSqlType({ rawSqlType: 'VARCHAR (16)', length: 16 }, { lowercase: true })).toBe('varchar(16)');
    expect(formatSqlType({ rawSqlType: 'DECIMAL (12,2)', precision: 12, scale: 2 })).toBe('DECIMAL(12, 2)');
  });

  it('appends precision/scale or length only when rawSqlType omits parentheses', () => {
    expect(formatSqlType({ rawSqlType: 'VARCHAR', length: 64 })).toBe('VARCHAR(64)');
    expect(formatSqlType({ rawSqlType: 'DECIMAL', precision: 10, scale: 2 }, { lowercase: true })).toBe(
      'decimal(10, 2)'
    );
    expect(formatSqlType({ rawSqlType: 'NUMERIC', precision: 8, scale: 0 })).toBe('NUMERIC(8)');
    expect(formatSqlType({ rawSqlType: 'BIGSERIAL' }, { lowercase: true })).toBe('bigserial');
  });
});

describe('shared UI primitives', () => {
  it('renders EmptyState title, description, and optional action', () => {
    render(
      <MantineProvider env="test">
        <EmptyState
          compact
          icon={<span aria-hidden="true">*</span>}
          title="No rollups configured"
          description="Balance totals automatically across child tables."
          action={<button type="button">Add Rollup</button>}
        />
      </MantineProvider>
    );

    expect(screen.getByText('No rollups configured')).toBeVisible();
    expect(screen.getByText('Balance totals automatically across child tables.')).toBeVisible();
    expect(screen.getByRole('button', { name: 'Add Rollup' })).toBeVisible();
  });

  it('renders crisp vector Talapatra emblem at compact sizes and full artwork at hero sizes', () => {
    const { container } = render(<BrandMark size={32} />);
    const svg = container.querySelector('svg');
    expect(svg).not.toBeNull();
    expect(svg?.getAttribute('height')).toBe('32');
    expect(svg?.getAttribute('width')).toBe('43');

    const { container: heroContainer } = render(<BrandMark size={112} />);
    const heroImg = heroContainer.querySelector('img');
    expect(heroImg).not.toBeNull();
    expect(heroImg?.getAttribute('src')).toBe('/talapatra-logo.png');
    expect(heroImg?.getAttribute('height')).toBe('112');
  });
});
