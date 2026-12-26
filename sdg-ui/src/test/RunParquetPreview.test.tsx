import { MantineProvider } from '@mantine/core';
import { render, screen } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { ArtifactPreviewModal } from '../components/runs/RunArtifactsAndModals';

describe('ArtifactPreviewModal Parquet preview', () => {
  it('renders codec badge, row/group counts, logical schema strip, and virtualized PreviewDataTable', () => {
    render(
      <MantineProvider env="test">
        <ArtifactPreviewModal
          previewFile={{
            path: 'orders.parquet',
            content: '',
            truncated: true,
            parquetPreview: {
              runId: 'run-pq-1',
              file: 'orders.parquet',
              totalRows: 1250,
              rowGroupCount: 3,
              codec: 'ZSTD',
              schema: [
                { name: 'ID', type: 'INT64', nullable: false },
                { name: 'AMOUNT', type: 'DECIMAL(12,2)', nullable: true },
              ],
              rows: [
                { ID: 101, AMOUNT: '42.50' },
                { ID: 102, AMOUNT: '99.00' },
              ],
            },
          }}
          onClose={vi.fn()}
        />
      </MantineProvider>
    );

    expect(screen.getByText('ZSTD')).toBeVisible();
    expect(screen.getByText(/1,250 rows · 3 row groups/i)).toBeVisible();
    expect(screen.getByText('ID: INT64')).toBeVisible();
    expect(screen.getByText('AMOUNT: DECIMAL(12,2)?')).toBeVisible();
    expect(screen.getByText(/Showing first 2 of 1,250 rows/i)).toBeVisible();
    expect(screen.getByRole('table')).toBeVisible();
    expect(screen.getByText('42.50')).toBeVisible();
  });

  it('renders empty message when Parquet file has 0 rows', () => {
    render(
      <MantineProvider env="test">
        <ArtifactPreviewModal
          previewFile={{
            path: 'empty.parquet',
            content: '',
            truncated: false,
            parquetPreview: {
              runId: 'run-pq-0',
              file: 'empty.parquet',
              totalRows: 0,
              rowGroupCount: 0,
              codec: 'UNCOMPRESSED',
              schema: [{ name: 'ID', type: 'INT64', nullable: false }],
              rows: [],
            },
          }}
          onClose={vi.fn()}
        />
      </MantineProvider>
    );

    expect(screen.getByText('UNCOMPRESSED')).toBeVisible();
    expect(screen.getByText(/0 rows · 0 row groups/i)).toBeVisible();
    expect(screen.getByText('Parquet file contains 0 rows.')).toBeVisible();
  });
});
