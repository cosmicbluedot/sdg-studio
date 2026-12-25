import { Group, Paper, Text, UnstyledButton } from '@mantine/core';
import { ChevronDown, ChevronRight } from 'lucide-react';
import { type ReactNode, useState } from 'react';

export interface StudioDisclosureBandProps {
  title: string;
  icon?: ReactNode;
  summary?: ReactNode;
  badge?: ReactNode;
  defaultOpened?: boolean;
  opened?: boolean;
  onToggle?: (next: boolean) => void;
  rightActions?: ReactNode;
  children: ReactNode;
}

/**
 * Calm hairline collapsible disclosure band for low-frequency tuning,
 * safety guardrails, and secondary read-only inventories.
 */
export function StudioDisclosureBand({
  title,
  icon,
  summary,
  badge,
  defaultOpened = false,
  opened: controlledOpened,
  onToggle,
  rightActions,
  children,
}: StudioDisclosureBandProps) {
  const [internalOpened, setInternalOpened] = useState(defaultOpened);
  const isOpened = controlledOpened ?? internalOpened;

  function handleToggle() {
    const next = !isOpened;
    if (controlledOpened === undefined) {
      setInternalOpened(next);
    }
    onToggle?.(next);
  }

  return (
    <Paper radius="md" className="sdg-disclosure-band">
      <Group justify="space-between" align="center" wrap="wrap" gap="xs" px="sm" py={8}>
        <UnstyledButton
          type="button"
          aria-expanded={isOpened}
          onClick={handleToggle}
          style={{ flex: 1, minWidth: 0, textAlign: 'left' }}
        >
          <Group justify="space-between" align="center" wrap="wrap" gap="xs">
            <Group gap={6} wrap="nowrap" style={{ minWidth: 0 }}>
              {isOpened ? (
                <ChevronDown size={14} opacity={0.7} aria-hidden="true" />
              ) : (
                <ChevronRight size={14} opacity={0.7} aria-hidden="true" />
              )}
              {icon}
              <Text size="xs" fw={600}>
                {title}
              </Text>
              {badge}
            </Group>
            {summary && (
              <Text size="11px" c="dimmed" ff="monospace" className="sdg-num" truncate>
                {summary}
              </Text>
            )}
          </Group>
        </UnstyledButton>
        {rightActions}
      </Group>

      {isOpened && <div className="sdg-disclosure-body">{children}</div>}
    </Paper>
  );
}
