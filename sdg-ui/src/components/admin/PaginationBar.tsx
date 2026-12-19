import { Group, Pagination, Text } from '@mantine/core';

export interface PaginationBarProps {
  page: number;
  totalPages: number;
  totalElements: number;
  size: number;
  onChange: (nextZeroBased: number) => void;
}

export function PaginationBar({ page, totalPages, totalElements, size, onChange }: PaginationBarProps) {
  const start = totalElements === 0 ? 0 : page * size + 1;
  const end = Math.min(totalElements, (page + 1) * size);
  return (
    <Group justify="space-between" align="center" wrap="wrap" gap="xs" mt="xs">
      <Text size="xs" c="dimmed">
        Showing{' '}
        <strong>
          {start.toLocaleString()}–{end.toLocaleString()}
        </strong>{' '}
        of <strong>{totalElements.toLocaleString()}</strong>
      </Text>
      {totalPages > 1 && (
        <Pagination size="xs" value={page + 1} total={totalPages} onChange={(p) => onChange(p - 1)} />
      )}
    </Group>
  );
}
