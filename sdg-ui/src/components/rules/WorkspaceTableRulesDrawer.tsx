import { ActionIcon, Badge, Button, Group, Select, Stack, Text } from '@mantine/core';
import { ArrowDown, ArrowRight, ArrowUp, Save, ShieldCheck } from 'lucide-react';
import { useEffect, useMemo, useState } from 'react';
import { formatSqlTableName, formatTableId, type ProjectConfig, type TableConfig, type TableDef } from '../../types';
import { type BusinessRuleSectionId, BusinessRulesPanel } from '../BusinessRulesPanel';
import { getTableRuleBadges } from '../sources/sourceHelpers';
import { StudioDrawer } from '../ui';
import { resolveTableConfigKey } from './ruleOverviewSummaries';

export interface WorkspaceTableRulesDrawerProps {
  opened: boolean;
  workspace: string;
  tables: TableDef[];
  allTables: TableDef[];
  activeTableKey: string | null;
  initialSection?: BusinessRuleSectionId | null;
  config: ProjectConfig;
  isDirty?: boolean;
  canEdit: boolean;
  onSelectActiveTable: (tableKey: string) => void;
  onConfigChange: (updated: ProjectConfig) => void;
  onSaveConfig?: (updated: ProjectConfig) => Promise<void>;
  onOpenFullTable: (tableKey: string, section?: BusinessRuleSectionId | null) => void;
  onClose: () => void;
}

export function WorkspaceTableRulesDrawer({
  opened,
  workspace,
  tables,
  allTables,
  activeTableKey,
  initialSection = null,
  config,
  isDirty = false,
  canEdit,
  onSelectActiveTable,
  onConfigChange,
  onSaveConfig,
  onOpenFullTable,
  onClose,
}: WorkspaceTableRulesDrawerProps) {
  const [saving, setSaving] = useState(false);

  const orderedTables = tables.length > 0 ? tables : allTables;
  const activeIndex = useMemo(
    () => (activeTableKey ? orderedTables.findIndex((t) => formatTableId(t.id) === activeTableKey) : -1),
    [orderedTables, activeTableKey]
  );

  const activeTableDef = useMemo(() => {
    if (!activeTableKey) return null;
    return allTables.find((t) => formatTableId(t.id) === activeTableKey) ?? null;
  }, [allTables, activeTableKey]);

  const tableLabel = activeTableDef ? formatSqlTableName(activeTableDef.id) : (activeTableKey ?? 'Table');
  const configKey =
    activeTableDef && activeTableKey
      ? resolveTableConfigKey(config, activeTableKey, tableLabel, activeTableDef.id.name)
      : '';
  const tableConfig: TableConfig = (configKey ? config.tables?.[configKey] : undefined) ?? {
    mode: 'GENERATE',
    columns: {},
  };

  const groupedSelectData = useMemo(() => {
    const groups = new Map<string, Array<{ value: string; label: string }>>();
    for (const t of orderedTables) {
      const fq = formatTableId(t.id);
      const groupName =
        t.id.dataSource && t.id.schema
          ? `${t.id.dataSource} · ${t.id.schema}`
          : (t.id.schema ?? t.id.dataSource ?? 'Tables');
      const ruleCount = getTableRuleBadges(t, config).length;
      const list = groups.get(groupName) ?? [];
      list.push({
        value: fq,
        label: ruleCount > 0 ? `${t.id.name} (${ruleCount})` : t.id.name,
      });
      groups.set(groupName, list);
    }
    return Array.from(groups.entries()).map(([group, items]) => ({ group, items }));
  }, [orderedTables, config]);

  const stepTable = (delta: -1 | 1) => {
    if (orderedTables.length <= 1 || activeIndex < 0) return;
    const nextIdx = (activeIndex + delta + orderedTables.length) % orderedTables.length;
    onSelectActiveTable(formatTableId(orderedTables[nextIdx].id));
  };

  useEffect(() => {
    if (!opened) return;
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.altKey && e.key === 'ArrowUp') {
        e.preventDefault();
        stepTable(-1);
      } else if (e.altKey && e.key === 'ArrowDown') {
        e.preventDefault();
        stepTable(1);
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  });

  async function handleSave() {
    if (!onSaveConfig) return;
    setSaving(true);
    try {
      await onSaveConfig(config);
    } finally {
      setSaving(false);
    }
  }

  return (
    <StudioDrawer
      opened={opened && Boolean(activeTableDef)}
      onClose={onClose}
      tier="wide"
      fillHeight
      title={`Table Business Rules — ${tableLabel}`}
      icon={<ShieldCheck size={16} color="var(--mantine-color-indigo-6)" aria-hidden="true" />}
      badge={
        <Badge size="xs" variant="light" color="indigo">
          Business Rules
        </Badge>
      }
      headerActions={
        activeTableKey ? (
          <Button
            size="compact-xs"
            variant="subtle"
            color="indigo"
            rightSection={<ArrowRight size={12} aria-hidden="true" />}
            onClick={() => onOpenFullTable(activeTableKey, initialSection)}
          >
            Open Full Table
          </Button>
        ) : null
      }
      footer={
        <Group justify="space-between" w="100%" wrap="wrap" gap="xs">
          <Text size="xs" c="dimmed">
            {isDirty ? 'Unsaved draft changes in this project.' : 'Tip: Alt+↑ / Alt+↓ switches tables.'}
          </Text>
          <Group gap="xs" wrap="nowrap">
            {isDirty && canEdit && onSaveConfig && (
              <Button
                size="xs"
                variant="light"
                color="indigo"
                loading={saving}
                leftSection={<Save size={13} aria-hidden="true" />}
                onClick={() => void handleSave()}
              >
                Save Changes
              </Button>
            )}
            <Button size="xs" color="indigo" onClick={onClose}>
              Done
            </Button>
          </Group>
        </Group>
      }
    >
      {activeTableDef && activeTableKey && (
        <Stack gap="sm" style={{ flex: 1, minHeight: 0 }}>
          {/* Compact grouped table switcher & ↑/↓ stepper bar */}
          <Group
            justify="space-between"
            wrap="wrap"
            gap="xs"
            pb="xs"
            style={{ borderBottom: '1px solid var(--sdg-border)' }}
          >
            <Group gap="xs" wrap="nowrap">
              <Select
                size="xs"
                w={260}
                searchable
                aria-label="Switch active table"
                data={groupedSelectData}
                value={activeTableKey}
                onChange={(val) => {
                  if (val) onSelectActiveTable(val);
                }}
              />
              <ActionIcon
                size={28}
                variant="default"
                aria-label="Previous table"
                disabled={orderedTables.length <= 1}
                onClick={() => stepTable(-1)}
              >
                <ArrowUp size={13} aria-hidden="true" />
              </ActionIcon>
              <ActionIcon
                size={28}
                variant="default"
                aria-label="Next table"
                disabled={orderedTables.length <= 1}
                onClick={() => stepTable(1)}
              >
                <ArrowDown size={13} aria-hidden="true" />
              </ActionIcon>
              {activeIndex >= 0 && (
                <Text size="xs" c="dimmed" className="sdg-num">
                  {activeIndex + 1} / {orderedTables.length}
                </Text>
              )}
            </Group>
          </Group>

          <BusinessRulesPanel
            key={activeTableKey}
            workspace={workspace}
            projectConfig={config}
            table={activeTableDef}
            allTables={allTables}
            tableConfig={tableConfig}
            canEdit={canEdit}
            embedded
            focusSection={initialSection}
            onUpdateTableConfig={(patch) => {
              onConfigChange({
                ...config,
                tables: {
                  ...(config.tables ?? {}),
                  [configKey]: { ...tableConfig, ...patch },
                },
              });
            }}
            onAddInvariant={(inv) => onConfigChange({ ...config, invariants: [...(config.invariants ?? []), inv] })}
            onJumpToTable={(targetKey) => onSelectActiveTable(targetKey)}
          />
        </Stack>
      )}
    </StudioDrawer>
  );
}
