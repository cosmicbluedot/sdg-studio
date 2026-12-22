import { Breadcrumbs, Button, Group, Select, Text, UnstyledButton } from '@mantine/core';
import { ArrowLeft, Eye, ShieldCheck } from 'lucide-react';
import { formatSqlTableName, formatTableId, type TableDef } from '../../types';
import type { NavSection } from '../../utils/routing';

interface WorkspaceBreadcrumbBarProps {
  activeWs: string;
  section: NavSection;
  selectedTable: string | null;
  tables: TableDef[];
  backLabel: string;
  currentLabel: string;
  onGoBack: () => void;
  onGoSources: () => void;
  onSwitchTable: (tableId: string) => void;
  onOpenBusinessRules: () => void;
  onOpenLivePreview?: () => void;
}

export function WorkspaceBreadcrumbBar({
  activeWs,
  section,
  selectedTable,
  tables,
  backLabel,
  currentLabel,
  onGoBack,
  onGoSources,
  onSwitchTable,
  onOpenBusinessRules,
  onOpenLivePreview,
}: WorkspaceBreadcrumbBarProps) {
  return (
    <Group
      justify="space-between"
      wrap="wrap"
      gap="xs"
      px="sm"
      py={6}
      mb="sm"
      style={{
        borderRadius: 8,
        background: 'var(--mantine-color-default)',
        border: '1px solid var(--mantine-color-default-border)',
      }}
    >
      <Group gap="sm" wrap="wrap">
        <Button
          size="compact-xs"
          variant="light"
          color="indigo"
          leftSection={<ArrowLeft size={12} />}
          onClick={onGoBack}
        >
          Back to {backLabel}
        </Button>
        <Breadcrumbs separator="/" fz="xs">
          <UnstyledButton onClick={onGoSources}>
            <Text size="xs" c="dimmed" fw={500}>
              {activeWs}
            </Text>
          </UnstyledButton>
          {section === 'rules' && (
            <UnstyledButton onClick={onGoSources}>
              <Text size="xs" c="dimmed" fw={500}>
                Tables
              </Text>
            </UnstyledButton>
          )}
          {section === 'rules' && tables.length > 1 ? (
            <Select
              size="xs"
              w={210}
              searchable
              aria-label="Switch active table"
              data={tables.map((t) => ({
                value: formatTableId(t.id),
                label: formatSqlTableName(t.id),
              }))}
              value={selectedTable}
              onChange={(v) => {
                if (v) onSwitchTable(v);
              }}
            />
          ) : (
            <Text size="xs" fw={600}>
              {currentLabel}
            </Text>
          )}
        </Breadcrumbs>
      </Group>
      {section === 'rules' && (
        <Group gap="xs" wrap="nowrap">
          {onOpenLivePreview && (
            <Button
              size="compact-xs"
              variant="light"
              color="indigo"
              leftSection={<Eye size={12} aria-hidden="true" />}
              onClick={onOpenLivePreview}
            >
              Preview Rows
            </Button>
          )}
          <Button
            size="compact-xs"
            variant="subtle"
            color="gray"
            leftSection={<ShieldCheck size={12} aria-hidden="true" />}
            onClick={onOpenBusinessRules}
          >
            All Business Rules
          </Button>
        </Group>
      )}
    </Group>
  );
}
