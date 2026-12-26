import { Accordion, ActionIcon, Button, Group, Stack, Text, Tooltip } from '@mantine/core';
import { Pencil, Trash2, X } from 'lucide-react';
import { type ReactNode, useEffect, useRef } from 'react';
import type { TableConfig } from '../../types';
import { RULE_GUIDE_META, RuleExamplePopover, type RuleGuideId } from '../RuleExamplePopover';

export function RuleAccordionHeader({
  icon,
  ruleId,
  badge,
}: {
  icon: ReactNode;
  ruleId: RuleGuideId;
  badge?: ReactNode;
}) {
  return (
    <Group gap={0} wrap="nowrap" pr="xs" align="center">
      <Accordion.Control icon={icon} style={{ flex: 1 }}>
        <Group gap="xs">
          <Text fw={600} size="sm">
            {RULE_GUIDE_META[ruleId].title}
          </Text>
          {badge}
        </Group>
      </Accordion.Control>
      <RuleExamplePopover ruleId={ruleId} />
    </Group>
  );
}

export function RuleSectionFrame({
  frameless,
  value,
  icon,
  ruleId,
  badge,
  children,
}: {
  frameless?: boolean;
  value: string;
  icon: ReactNode;
  ruleId: RuleGuideId;
  badge?: ReactNode;
  children: ReactNode;
}) {
  if (frameless) {
    return (
      <Stack gap="sm">
        <Group gap="xs" wrap="wrap" align="center">
          {icon}
          <Text fw={700} size="sm">
            {RULE_GUIDE_META[ruleId].title}
          </Text>
          {badge}
          <RuleExamplePopover ruleId={ruleId} size="sm" />
        </Group>
        {children}
      </Stack>
    );
  }
  return (
    <Accordion.Item value={value}>
      <RuleAccordionHeader icon={icon} ruleId={ruleId} badge={badge} />
      <Accordion.Panel>{children}</Accordion.Panel>
    </Accordion.Item>
  );
}

export const DAY_GAP_CURVE_OPTIONS = [
  { value: 'UNIFORM', label: 'Flat' },
  { value: 'EXPONENTIAL', label: 'Exponential' },
  { value: 'LOG_NORMAL', label: 'Log-Normal' },
  { value: 'NORMAL', label: 'Bell (Normal)' },
];

export type UndoDeleteNotifier = (label: string, restorePatch: Partial<TableConfig>) => void;

export function parseAnchorParentCol(expr?: string): string | null {
  if (!expr) return null;
  const m = /^#parent\s*\[\s*['"]([^'"]+)['"]\s*\]$/.exec(expr.trim());
  return m ? m[1] : null;
}

export function buildAnchorDropdownData(
  parentDateColumnOptions: string[],
  drivingParentName?: string
): { value: string; label: string }[] {
  return [
    { value: '__NONE__', label: 'Run Reference Date (Today)' },
    ...parentDateColumnOptions.map((c) => ({
      value: `col::${c}`,
      label: `Start from ${drivingParentName ?? 'parent'}.${c}`,
    })),
  ];
}

export function useEscapeToCancel(active: boolean, onCancel: () => void): void {
  const onCancelRef = useRef(onCancel);
  onCancelRef.current = onCancel;

  useEffect(() => {
    if (!active) return;
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        onCancelRef.current();
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [active]);
}

interface RuleRowActionsProps {
  editLabel: string;
  deleteLabel: string;
  editColor: string;
  onEdit: () => void;
  onDelete: () => void;
  gap?: number;
  iconSize?: number;
  nowrap?: boolean;
}

export function RuleRowActions({
  editLabel,
  deleteLabel,
  editColor,
  onEdit,
  onDelete,
  gap = 4,
  iconSize = 12,
  nowrap = false,
}: RuleRowActionsProps) {
  return (
    <Group gap={gap} wrap={nowrap ? 'nowrap' : undefined}>
      <Tooltip label={editLabel}>
        <ActionIcon size="sm" color={editColor} variant="subtle" aria-label={editLabel} onClick={onEdit}>
          <Pencil size={iconSize} />
        </ActionIcon>
      </Tooltip>
      <Tooltip label={deleteLabel}>
        <ActionIcon
          className="sdg-danger-hover"
          size="sm"
          color="gray"
          variant="subtle"
          aria-label={deleteLabel}
          onClick={onDelete}
        >
          <Trash2 size={iconSize} />
        </ActionIcon>
      </Tooltip>
    </Group>
  );
}

interface RuleFormHeaderProps {
  title: string;
  color: string;
  isEditing: boolean;
  onCancel: () => void;
}

export function RuleFormHeader({ title, color, isEditing, onCancel }: RuleFormHeaderProps) {
  return (
    <Group justify="space-between">
      <Text size="xs" fw={600} c={color}>
        {title}
      </Text>
      {isEditing && (
        <Button size="compact-xs" variant="light" color="red" leftSection={<X size={11} />} onClick={onCancel}>
          Cancel Edit
        </Button>
      )}
    </Group>
  );
}
