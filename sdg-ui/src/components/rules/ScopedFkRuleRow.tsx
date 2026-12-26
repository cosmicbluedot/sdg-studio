import { Badge, Code, Group, Text } from '@mantine/core';
import type { ScopedForeignKeyConfig } from '../../types';
import { RuleRowActions } from './ruleAccordionShared';

interface ScopedFkRuleRowProps {
  sfk: ScopedForeignKeyConfig;
  isEditing: boolean;
  canEdit: boolean;
  onEdit: () => void;
  onDelete: () => void;
}

export function ScopedFkRuleRow({ sfk, isEditing, canEdit, onEdit, onDelete }: ScopedFkRuleRowProps) {
  return (
    <Group
      justify="space-between"
      p={8}
      bg={isEditing ? 'var(--mantine-color-gray-light)' : undefined}
      style={{ border: '1px solid var(--sdg-border)', borderRadius: 6 }}
    >
      <Group gap="xs" wrap="wrap">
        <Badge size="xs" color="gray" variant="light">
          Same-Owner
        </Badge>
        <Text size="xs" fw={600}>
          {sfk.name || sfk.fkColumns.join(', ')}
        </Text>
        <Code>
          {sfk.fkColumns.join(', ')} → parent.{sfk.matchColumn} == {sfk.localColumn}
        </Code>
        <Badge size="xs" color="gray" variant="outline">
          {sfk.fallbackPolicy ?? 'NULL_IF_NULLABLE'}
        </Badge>
      </Group>
      {canEdit && (
        <RuleRowActions
          editLabel="Edit rule"
          deleteLabel="Delete rule"
          editColor="gray"
          onEdit={onEdit}
          onDelete={onDelete}
        />
      )}
    </Group>
  );
}
