import { Group, Stack, Text, ThemeIcon } from '@mantine/core';
import type { ReactNode } from 'react';

interface EmptyStateProps {
  icon: ReactNode;
  title: string;
  description: string;
  action?: ReactNode;
  compact?: boolean;
}

/**
 * Calm, centered empty-state surface replacing raw disabled form skeletons when a section has 0 items.
 */
export function EmptyState({ icon, title, description, action, compact = false }: EmptyStateProps) {
  return (
    <Stack
      align="center"
      justify="center"
      gap={compact ? 6 : 'xs'}
      py={compact ? 'md' : 'xl'}
      px="md"
      className="sdg-empty-state"
    >
      <ThemeIcon size={compact ? 32 : 38} radius="md" variant="light" color="gray">
        {icon}
      </ThemeIcon>
      <Stack gap={2} align="center" maw={440}>
        <Text size="sm" fw={600} ta="center">
          {title}
        </Text>
        <Text size="xs" c="dimmed" ta="center">
          {description}
        </Text>
      </Stack>
      {action && (
        <Group justify="center" mt={compact ? 2 : 4}>
          {action}
        </Group>
      )}
    </Stack>
  );
}
