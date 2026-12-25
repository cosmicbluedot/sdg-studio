import { Badge, Checkbox, Group, Text, Tooltip } from '@mantine/core';

interface TableScopeRowProps {
  tableName: string;
  checked: boolean;
  isParent: boolean;
  isChild: boolean;
  reason?: string;
  onToggle: (tableName: string) => void;
}

export function TableScopeRow({ tableName, checked, isParent, isChild, reason, onToggle }: TableScopeRowProps) {
  return (
    <Group
      justify="space-between"
      wrap="nowrap"
      px={8}
      py={4}
      style={{
        borderRadius: 6,
        cursor: 'pointer',
        background: checked ? 'var(--mantine-color-indigo-light)' : undefined,
      }}
      onClick={() => onToggle(tableName)}
    >
      <Group gap={8} wrap="nowrap" style={{ minWidth: 0 }}>
        <Checkbox size="xs" checked={checked} onChange={() => {}} style={{ pointerEvents: 'none' }} />
        <Text size="xs" ff="monospace" fw={checked ? 600 : 400} truncate>
          {tableName}
        </Text>
      </Group>
      <Group gap={4} wrap="nowrap" style={{ flexShrink: 0 }}>
        {reason && (
          <Tooltip label={reason}>
            <Text size="xs" c="dimmed" truncate maw={180}>
              {reason}
            </Text>
          </Tooltip>
        )}
        {isParent && (
          <Badge size="xs" color="teal" variant="light">
            Parent FK
          </Badge>
        )}
        {isChild && (
          <Badge size="xs" color="gray" variant="light">
            Child
          </Badge>
        )}
      </Group>
    </Group>
  );
}
