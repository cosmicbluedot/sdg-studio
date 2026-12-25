import { useCallback, useMemo, useState } from 'react';
import {
  ActionIcon,
  Alert,
  Badge,
  Button,
  Card,
  Drawer,
  Group,
  Popover,
  Select,
  Stack,
  Switch,
  Table,
  Text,
  ThemeIcon,
  Title,
  Tooltip,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { ArrowRight, ExternalLink, Pencil, RotateCcw, Save, ShieldCheck, Sparkles, Trash2 } from 'lucide-react';
import {
  formatSqlTableName,
  formatTableId,
  type ProjectConfig,
  type SchemaResponse,
  type TableConfig,
  type TableDef,
} from '../types';
import { BusinessRulesPanel, type BusinessRuleSectionId } from './BusinessRulesPanel';
import { RulePatternCatalog } from './rules/RulePatternCatalog';
import { RuleWizardModal } from './rules/RuleWizardModal';
import { buildRuleSummaries, resolveTableConfigKey, type WizardRuleKind } from './rules/ruleOverviewSummaries';

interface BusinessRulesOverviewProps {
  workspace: string;
  schema: SchemaResponse;
  config: ProjectConfig;
  isDirty: boolean;
  canEdit?: boolean;
  hideInlineSaveActions?: boolean;
  onConfigChange: (updated: ProjectConfig) => void;
  onSaveConfig: (updated: ProjectConfig) => Promise<void>;
  onRevertConfig: () => void;
  onJumpToTable: (tableKey: string, focusSection?: BusinessRuleSectionId) => void;
}

export { countProjectBusinessRules } from '../utils/projectHelpers';

export function BusinessRulesOverview({
  workspace,
  schema,
  config,
  isDirty,
  canEdit = true,
  hideInlineSaveActions = false,
  onConfigChange,
  onSaveConfig,
  onRevertConfig,
  onJumpToTable,
}: BusinessRulesOverviewProps) {
  const [saving, setSaving] = useState(false);
  const [wizardOpen, setWizardOpen] = useState(false);
  const [wizardKind, setWizardKind] = useState<WizardRuleKind>('cardinality');
  const [wizardSession, setWizardSession] = useState(0);

  // Slide-over rule editor drawer (keeps user right inside Business Rules & Lifecycles!)
  const [drawerTarget, setDrawerTarget] = useState<{
    tableKey: string;
    sectionId: BusinessRuleSectionId;
  } | null>(null);
  const [confirmDeleteId, setConfirmDeleteId] = useState<string | null>(null);

  const tableByKey = useMemo(() => {
    const map = new Map<string, TableDef>();
    for (const t of schema.tables) map.set(formatTableId(t.id), t);
    return map;
  }, [schema.tables]);

  const deleteWithUndo = useCallback(
    (desc: string, nextConfig: ProjectConfig) => {
      const prevConfig = config;
      onConfigChange(nextConfig);
      const id = `undo-overview-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`;
      notifications.show({
        id,
        color: 'gray',
        autoClose: 6000,
        title: 'Business rule removed',
        message: (
          <Group justify="space-between" gap="xs" wrap="nowrap">
            <Text size="xs">{desc}</Text>
            <Button
              size="compact-xs"
              variant="light"
              color="indigo"
              leftSection={<RotateCcw size={11} />}
              onClick={() => {
                onConfigChange(prevConfig);
                notifications.hide(id);
              }}
            >
              Undo
            </Button>
          </Group>
        ),
      });
    },
    [config, onConfigChange]
  );

  // Flatten all configured rules across all tables into plain-English rows with direct Delete (+ Undo), Verify Toggle & Slide-Over Edit
  const summaries = useMemo(
    () =>
      buildRuleSummaries({
        tables: schema.tables,
        config,
        onConfigChange,
        onDeleteWithUndo: deleteWithUndo,
      }),
    [schema.tables, config, onConfigChange, deleteWithUndo]
  );

  function openWizard(kind: WizardRuleKind) {
    setWizardKind(kind);
    setWizardSession((prev) => prev + 1);
    setWizardOpen(true);
  }

  async function handleSave() {
    setSaving(true);
    try {
      await onSaveConfig(config);
    } finally {
      setSaving(false);
    }
  }

  const drawerTableDef = drawerTarget ? (tableByKey.get(drawerTarget.tableKey) ?? null) : null;
  const drawerLabel = drawerTableDef ? formatSqlTableName(drawerTableDef.id) : '';
  const drawerConfigKey =
    drawerTableDef && drawerTarget
      ? resolveTableConfigKey(config, drawerTarget.tableKey, drawerLabel, drawerTableDef.id.name)
      : '';
  const drawerTableCfg: TableConfig = (drawerConfigKey ? config.tables?.[drawerConfigKey] : undefined) ?? {
    mode: 'GENERATE',
    columns: {},
  };

  return (
    <Stack gap="md">
      {/* Header */}
      <Card withBorder padding="md">
        <Group justify="space-between" wrap="wrap" gap="sm">
          <div>
            <Group gap="xs">
              <ThemeIcon variant="light" color="indigo" size="md">
                <ShieldCheck size={16} />
              </ThemeIcon>
              <Title order={4}>Business Rules &amp; Lifecycles</Title>
              <Badge variant="light" color="indigo">
                {summaries.length} active rule{summaries.length === 1 ? '' : 's'}
              </Badge>
            </Group>
            <Text size="xs" c="dimmed" mt={4}>
              Define the real-world rules that don&apos;t exist in SQL DDL — in one place. SDG generates 100% legal data
              on the first pass and automatically verifies <strong>0 violations</strong> in every Quality Report.
            </Text>
          </div>
          {canEdit && !hideInlineSaveActions && (
            <Group gap="xs">
              {isDirty && (
                <Button size="xs" variant="default" leftSection={<RotateCcw size={13} />} onClick={onRevertConfig}>
                  Revert
                </Button>
              )}
              <Button
                size="xs"
                leftSection={<Save size={13} />}
                loading={saving}
                disabled={!isDirty}
                onClick={handleSave}
              >
                Save Changes
              </Button>
            </Group>
          )}
        </Group>
      </Card>

      {/* Guided Quick-Add Cards (Pick what you want to enforce in plain English) */}
      {canEdit && (
        <RulePatternCatalog
          tables={schema.tables}
          onOpenWizard={openWizard}
          onOpenDrawer={(tableKey, sectionId) => setDrawerTarget({ tableKey, sectionId })}
        />
      )}

      {/* All Active Rules Across All Tables */}
      <Card withBorder padding="md">
        <Group justify="space-between" mb="sm">
          <Group gap="xs">
            <Sparkles size={15} color="var(--mantine-color-indigo-6)" />
            <Title order={5}>All Configured Business Rules Across Project ({summaries.length})</Title>
          </Group>
          <Badge variant="light" color="teal">
            {(config.invariants ?? []).length} Quality-Report verification checks enabled
          </Badge>
        </Group>

        {summaries.length === 0 ? (
          <Alert variant="light" color="gray">
            <Text size="xs">
              No cross-table business rules configured yet. Click any of the 8 pattern cards above to create one in
              seconds.
            </Text>
          </Alert>
        ) : (
          <Table striped highlightOnHover withTableBorder fz="xs">
            <Table.Thead>
              <Table.Tr>
                <Table.Th>Table</Table.Th>
                <Table.Th>Rule Pattern</Table.Th>
                <Table.Th>What It Does</Table.Th>
                <Table.Th w={118}>Quality Check</Table.Th>
                <Table.Th w={170} />
              </Table.Tr>
            </Table.Thead>
            <Table.Tbody>
              {summaries.map((s) => (
                <Table.Tr key={s.id}>
                  <Table.Td ff="monospace" fw={600}>
                    {s.tableLabel}
                  </Table.Td>
                  <Table.Td>
                    <Badge size="xs" variant="light" color={s.badgeColor}>
                      {s.category}
                    </Badge>
                  </Table.Td>
                  <Table.Td>
                    <Text size="xs" fw={500}>
                      {s.summary}
                    </Text>
                    <Text size="11px" c="dimmed">
                      {s.detail}
                    </Text>
                  </Table.Td>
                  <Table.Td>
                    {s.onToggleVerify && canEdit ? (
                      <Tooltip
                        label={
                          s.verified
                            ? 'Verified in Quality Reports (click to disable)'
                            : 'Click to attach Quality Report verification check'
                        }
                      >
                        <Switch
                          size="xs"
                          color="indigo"
                          checked={s.verified}
                          label={s.verified ? 'Verified' : 'Off'}
                          onChange={() => s.onToggleVerify?.()}
                        />
                      </Tooltip>
                    ) : (
                      <Tooltip
                        label={
                          s.verified
                            ? ['linked-columns', 'null-groups', 'time-series', 'cat-deps'].includes(s.sectionId)
                              ? 'Automatically measured in Quality Report → Statistical Fidelity'
                              : 'Automatically enforced during generation'
                            : 'No check attached'
                        }
                      >
                        <Badge size="xs" variant="light" color={s.verified ? 'teal' : 'gray'}>
                          {s.verified ? 'Built-in ✓' : '—'}
                        </Badge>
                      </Tooltip>
                    )}
                  </Table.Td>
                  <Table.Td>
                    <Group gap={4} justify="flex-end" wrap="nowrap">
                      <Button
                        size="compact-xs"
                        variant="light"
                        color="indigo"
                        leftSection={<Pencil size={11} />}
                        onClick={() => setDrawerTarget({ tableKey: s.tableKey, sectionId: s.sectionId })}
                      >
                        Edit Rule
                      </Button>
                      <Tooltip label="Open full table editor">
                        <ActionIcon
                          size={24}
                          variant="subtle"
                          color="gray"
                          onClick={() => onJumpToTable(s.tableKey, s.sectionId)}
                          aria-label="Open full table editor"
                        >
                          <ExternalLink size={12} />
                        </ActionIcon>
                      </Tooltip>
                      {canEdit &&
                        (s.confirmDeleteLabel ? (
                          <Popover
                            opened={confirmDeleteId === s.id}
                            onChange={(o) => setConfirmDeleteId(o ? s.id : null)}
                            position="bottom-end"
                            withArrow
                            shadow="md"
                          >
                            <Popover.Target>
                              <Tooltip label="Delete this rule">
                                <ActionIcon
                                  className="sdg-danger-hover"
                                  size={24}
                                  variant="subtle"
                                  color="gray"
                                  aria-label="Delete this rule"
                                  onClick={() => setConfirmDeleteId(s.id)}
                                >
                                  <Trash2 size={13} />
                                </ActionIcon>
                              </Tooltip>
                            </Popover.Target>
                            <Popover.Dropdown p="xs">
                              <Stack gap={6}>
                                <Text size="xs" fw={600}>
                                  {s.confirmDeleteLabel}
                                </Text>
                                <Group justify="flex-end" gap={6}>
                                  <Button size="compact-xs" variant="default" onClick={() => setConfirmDeleteId(null)}>
                                    Cancel
                                  </Button>
                                  <Button
                                    size="compact-xs"
                                    color="red"
                                    onClick={() => {
                                      setConfirmDeleteId(null);
                                      s.onDelete();
                                    }}
                                  >
                                    Delete
                                  </Button>
                                </Group>
                              </Stack>
                            </Popover.Dropdown>
                          </Popover>
                        ) : (
                          <Tooltip label="Delete this rule">
                            <ActionIcon
                              className="sdg-danger-hover"
                              size={24}
                              variant="subtle"
                              color="gray"
                              aria-label="Delete this rule"
                              onClick={s.onDelete}
                            >
                              <Trash2 size={13} />
                            </ActionIcon>
                          </Tooltip>
                        ))}
                    </Group>
                  </Table.Td>
                </Table.Tr>
              ))}
            </Table.Tbody>
          </Table>
        )}
      </Card>

      {/* Guided Rule Creation Modal */}
      <RuleWizardModal
        opened={wizardOpen}
        wizardKind={wizardKind}
        sessionKey={wizardSession}
        tables={schema.tables}
        tableByKey={tableByKey}
        config={config}
        onConfigChange={onConfigChange}
        onClose={() => setWizardOpen(false)}
      />

      {/* Slide-over Rule Editor Drawer — edit any table's rules without leaving the overview! */}
      <Drawer
        opened={Boolean(drawerTarget && drawerTableDef)}
        onClose={() => setDrawerTarget(null)}
        position="right"
        size="xl"
        title={
          drawerTableDef ? (
            <Group justify="space-between" gap="sm" wrap="wrap" style={{ width: '100%' }}>
              <Group gap="xs">
                <ThemeIcon size="sm" variant="light" color="indigo">
                  <ShieldCheck size={14} />
                </ThemeIcon>
                {drawerTarget &&
                ['linked-columns', 'null-groups', 'time-series', 'cat-deps'].includes(drawerTarget.sectionId) ? (
                  <Select
                    size="xs"
                    w={220}
                    aria-label="Target table"
                    data={schema.tables.map((t) => ({
                      value: formatTableId(t.id),
                      label: formatSqlTableName(t.id),
                    }))}
                    value={drawerTarget.tableKey}
                    onChange={(v) => v && setDrawerTarget({ tableKey: v, sectionId: drawerTarget.sectionId })}
                    searchable
                  />
                ) : (
                  <Text fw={700} size="sm">
                    {drawerLabel}
                  </Text>
                )}
                <Badge size="xs" variant="light" color="indigo">
                  Business Rules
                </Badge>
              </Group>
              <Button
                size="compact-xs"
                variant="subtle"
                color="indigo"
                rightSection={<ArrowRight size={12} />}
                onClick={() => {
                  const target = drawerTarget!;
                  setDrawerTarget(null);
                  onJumpToTable(target.tableKey, target.sectionId);
                }}
              >
                Open Full Table
              </Button>
            </Group>
          ) : null
        }
        styles={{ title: { flex: 1 } }}
      >
        {drawerTableDef && drawerTarget && (
          <BusinessRulesPanel
            key={`${drawerTarget.tableKey}::${drawerTarget.sectionId}`}
            workspace={workspace}
            projectConfig={config}
            table={drawerTableDef}
            allTables={schema.tables}
            tableConfig={drawerTableCfg}
            canEdit={canEdit}
            focusSection={drawerTarget.sectionId}
            onUpdateTableConfig={(patch) => {
              onConfigChange({
                ...config,
                tables: {
                  ...(config.tables ?? {}),
                  [drawerConfigKey]: { ...drawerTableCfg, ...patch },
                },
              });
            }}
            onAddInvariant={(inv) => onConfigChange({ ...config, invariants: [...(config.invariants ?? []), inv] })}
            onJumpToTable={(targetKey) => {
              setDrawerTarget({ tableKey: targetKey, sectionId: 'cardinality' });
            }}
          />
        )}
      </Drawer>
    </Stack>
  );
}
