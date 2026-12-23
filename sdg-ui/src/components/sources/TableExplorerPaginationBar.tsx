import { Group, Pagination, Select, Text } from '@mantine/core';

export interface TableExplorerPaginationBarProps {
  page: number;
  pageSize: number;
  totalItems: number;
  pageSizeOptions?: number[];
  itemLabel?: string;
  onPageChange: (nextPage: number) => void;
  onPageSizeChange: (nextSize: number) => void;
}

const DEFAULT_PAGE_SIZES = [15, 25, 50, 100];

export function TableExplorerPaginationBar({
  page,
  pageSize,
  totalItems,
  pageSizeOptions = DEFAULT_PAGE_SIZES,
  itemLabel = 'tables',
  onPageChange,
  onPageSizeChange,
}: TableExplorerPaginationBarProps) {
  const totalPages = Math.max(1, Math.ceil(totalItems / pageSize));
  const clampedPage = Math.min(Math.max(1, page), totalPages);
  const start = totalItems === 0 ? 0 : (clampedPage - 1) * pageSize + 1;
  const end = Math.min(totalItems, clampedPage * pageSize);

  return (
    <Group
      justify="space-between"
      align="center"
      wrap="wrap"
      gap="xs"
      px="sm"
      py={8}
      style={{
        borderTop: '1px solid var(--sdg-border)',
        background: 'var(--sdg-surface-subtle)',
        borderBottomLeftRadius: 8,
        borderBottomRightRadius: 8,
      }}
    >
      <Group gap="sm" align="center" wrap="wrap">
        <Text size="xs" c="dimmed" aria-live="polite">
          Showing{' '}
          <strong>
            {start.toLocaleString()}–{end.toLocaleString()}
          </strong>{' '}
          of <strong>{totalItems.toLocaleString()}</strong> {itemLabel}
        </Text>
        <Group gap={6} align="center" wrap="nowrap">
          <Text size="xs" c="dimmed" component="label" htmlFor="sdg-table-page-size">
            Per page
          </Text>
          <Select
            id="sdg-table-page-size"
            aria-label="Tables per page"
            size="xs"
            w={78}
            allowDeselect={false}
            value={String(pageSize)}
            onChange={(val) => {
              const parsed = Number(val);
              if (Number.isFinite(parsed) && parsed > 0) onPageSizeChange(parsed);
            }}
            data={pageSizeOptions.map((n) => ({ value: String(n), label: String(n) }))}
          />
        </Group>
      </Group>

      {totalPages > 1 && (
        <Pagination
          size="xs"
          value={clampedPage}
          total={totalPages}
          siblings={1}
          boundaries={1}
          getControlProps={(control) => ({
            'aria-label':
              control === 'previous'
                ? 'Previous page'
                : control === 'next'
                  ? 'Next page'
                  : control === 'first'
                    ? 'First page'
                    : 'Last page',
          })}
          onChange={onPageChange}
        />
      )}
    </Group>
  );
}
