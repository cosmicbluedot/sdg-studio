import { Group, Pagination, Select, Text } from '@mantine/core';

export interface PaginationBarProps {
  page: number;
  totalPages: number;
  totalElements: number;
  size: number;
  onChange: (nextZeroBased: number) => void;
  pageSizeOptions?: number[];
  onSizeChange?: (nextSize: number) => void;
  anchored?: boolean;
}

export function PaginationBar({
  page,
  totalPages,
  totalElements,
  size,
  onChange,
  pageSizeOptions,
  onSizeChange,
  anchored = false,
}: PaginationBarProps) {
  const start = totalElements === 0 ? 0 : page * size + 1;
  const end = Math.min(totalElements, (page + 1) * size);
  return (
    <Group
      justify="space-between"
      align="center"
      wrap="wrap"
      gap="xs"
      mt={anchored ? 0 : 'xs'}
      px={anchored ? 'sm' : 0}
      py={anchored ? 8 : 0}
      style={
        anchored
          ? {
              borderTop: '1px solid var(--sdg-border)',
              background: 'var(--sdg-surface-subtle)',
            }
          : undefined
      }
    >
      <Group gap="sm" align="center" wrap="wrap">
        <Text size="xs" c="dimmed" aria-live="polite">
          Showing{' '}
          <strong>
            {start.toLocaleString()}–{end.toLocaleString()}
          </strong>{' '}
          of <strong>{totalElements.toLocaleString()}</strong>
        </Text>
        {pageSizeOptions && onSizeChange && (
          <Group gap={6} align="center" wrap="nowrap">
            <Text size="xs" c="dimmed">
              Per page
            </Text>
            <Select
              aria-label="Rows per page"
              size="xs"
              w={74}
              allowDeselect={false}
              value={String(size)}
              onChange={(val) => {
                const parsed = Number(val);
                if (Number.isFinite(parsed) && parsed > 0) onSizeChange(parsed);
              }}
              data={pageSizeOptions.map((n) => ({ value: String(n), label: String(n) }))}
            />
          </Group>
        )}
      </Group>
      {totalPages > 1 && (
        <Pagination
          size="xs"
          value={page + 1}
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
          onChange={(p) => onChange(p - 1)}
        />
      )}
    </Group>
  );
}
