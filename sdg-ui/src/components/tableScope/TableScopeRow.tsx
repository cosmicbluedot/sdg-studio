import { Badge, Checkbox, Group, Text, Tooltip, UnstyledButton } from '@mantine/core';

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
    <UnstyledButton
      type="button"
      role="checkbox"
      aria-checked={checked}
      aria-label={tableName}
      onClick={() => onToggle(tableName)}
      style={{
        display: 'flex',
        alignItems: 'center',
        justifyContent: 'space-between',
        gap: 8,
        width: '100%',
        minHeight: 30,
        paddingInline: 8,
        paddingBlock: 4,
        borderRadius: 6,
        textAlign: 'left',
        background: checked ? 'var(--mantine-color-indigo-light)' : undefined,
      }}
    >
      <Group gap={8} wrap="nowrap" style={{ minWidth: 0 }}>
        <Checkbox
          size="xs"
          checked={checked}
          tabIndex={-1}
          aria-hidden="true"
          readOnly
          style={{ pointerEvents: 'none' }}
        />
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
    </UnstyledButton>
  );
}
