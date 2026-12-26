import { ActionIcon, Group } from '@mantine/core';
import { Trash2 } from 'lucide-react';
import type { ReactNode } from 'react';
import type { TableConfig } from '../../types';

export interface BaseTabProps {
  tableCfg: TableConfig;
  allColNames: string[];
  canEdit: boolean;
  onUpdateTableConfig: (patch: Partial<TableConfig>) => void;
}

export function RuleListRow({
  canEdit,
  removeLabel,
  onRemove,
  children,
}: {
  canEdit: boolean;
  removeLabel?: string;
  onRemove: () => void;
  children: ReactNode;
}) {
  return (
    <Group justify="space-between" px="sm" py={6} style={{ border: '1px solid var(--sdg-border)', borderRadius: 8 }}>
      {children}
      {canEdit && (
        <ActionIcon
          className="sdg-danger-hover"
          size="sm"
          variant="subtle"
          color="gray"
          aria-label={removeLabel}
          onClick={onRemove}
        >
          <Trash2 size={14} />
        </ActionIcon>
      )}
    </Group>
  );
}
