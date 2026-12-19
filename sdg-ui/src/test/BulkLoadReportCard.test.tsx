import { MantineProvider } from '@mantine/core';
import { render, screen } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { BulkLoadReportCard } from '../components/BulkLoadReportCard';

describe('BulkLoadReportCard', () => {
  it('renders nothing when report is absent or empty', () => {
    const { container, rerender } = render(
      <MantineProvider>
        <BulkLoadReportCard report={null} />
      </MantineProvider>
    );
    expect(container.querySelector('table')).toBeNull();

    rerender(
      <MantineProvider>
        <BulkLoadReportCard
          report={{
            requestedMode: 'AUTO',
            totalRows: 0,
            durationMs: 0,
            rowsPerSecond: 0,
            tables: [],
            notes: [],
          }}
        />
      </MantineProvider>
    );
    expect(container.querySelector('table')).toBeNull();
  });

  it('displays native loader badges, throughput, and notes', () => {
    render(
      <MantineProvider>
        <BulkLoadReportCard
          report={{
            requestedMode: 'AUTO',
            totalRows: 12000,
            durationMs: 500,
            rowsPerSecond: 24000,
            tables: [
              {
                table: 'public.orders',
                loader: 'PG_COPY',
                rows: 10000,
                durationMs: 300,
                rowsPerSecond: 33333,
                fallbackReason: null,
              },
              {
                table: 'public.audit',
                loader: 'JDBC_BATCH_TUNED',
                rows: 2000,
                durationMs: 200,
                rowsPerSecond: 10000,
                fallbackReason: 'Fallback because identity column requested',
              },
            ],
            notes: ['PostgreSQL COPY FROM STDIN used for 1 table'],
          }}
        />
      </MantineProvider>
    );

    expect(screen.getByText('Bulk Loader Telemetry (AUTO)')).toBeInTheDocument();
    expect(screen.getByText('1/2 native')).toBeInTheDocument();
    expect(screen.getByText('24,000 rows/s')).toBeInTheDocument();
    expect(screen.getByText('public.orders')).toBeInTheDocument();
    expect(screen.getByText('PG_COPY')).toBeInTheDocument();
    expect(screen.getByText('JDBC_BATCH_TUNED')).toBeInTheDocument();
    expect(screen.getByText(/PostgreSQL COPY FROM STDIN used/)).toBeInTheDocument();
  });
});
