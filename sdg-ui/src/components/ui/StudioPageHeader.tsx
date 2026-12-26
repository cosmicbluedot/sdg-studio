import { Group, Stack, Text, Title } from '@mantine/core';
import type { ReactNode } from 'react';
import { ProjectNamePill } from './ProjectNamePill';

export interface StudioPageHeaderProps {
  title: string;
  workspace?: string;
  subtitle?: ReactNode;
  badges?: ReactNode;
  icon?: ReactNode;
  actions?: ReactNode;
  order?: 3 | 4 | 5;
}

/**
 * Frameless page header establishing consistent typography, workspace pill,
 * metadata badges, and single right-aligned action cluster across all Studio views.
 */
export function StudioPageHeader({
  title,
  workspace,
  subtitle,
  badges,
  icon,
  actions,
  order = 4,
}: StudioPageHeaderProps) {
  return (
    <Group justify="space-between" align="flex-start" wrap="wrap" gap="sm">
      <Stack gap={2} style={{ flex: 1, minWidth: 0 }}>
        <Group gap="xs" wrap="wrap" align="center">
          {icon}
          <Title order={order} className="sdg-page-title">
            <span>{title}</span>
            {workspace && (
              <>
                {' '}
                <ProjectNamePill workspace={workspace} />
              </>
            )}
          </Title>
          {badges}
        </Group>
        {subtitle && (
          <Text size="xs" c="dimmed">
            {subtitle}
          </Text>
        )}
      </Stack>
      {actions && (
        <Group gap="xs" wrap="nowrap" style={{ flexShrink: 0 }}>
          {actions}
        </Group>
      )}
    </Group>
  );
}
