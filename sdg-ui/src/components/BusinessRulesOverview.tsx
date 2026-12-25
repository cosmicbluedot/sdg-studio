import { Badge, Button, Group, SegmentedControl, Select, Stack, Text, TextInput } from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { ArrowRight, Plus, RotateCcw, Save, Search, ShieldCheck, Sparkles } from 'lucide-react';
import { useCallback, useMemo, useState } from 'react';
import {
  formatSqlTableName,
  formatTableId,
  type ProjectConfig,
  type SchemaResponse,
  type TableConfig,
  type TableDef,
} from '../types';
import { BusinessRulesPanel, type BusinessRuleSectionId } from './BusinessRulesPanel';
import { BusinessRuleComposerDrawer, type ComposerPatternId } from './rules/BusinessRuleComposerDrawer';
import { BusinessRulesLedgerRows } from './rules/BusinessRulesLedgerRows';
import { buildRuleSummaries, resolveTableConfigKey } from './rules/ruleOverviewSummaries';
import { StudioDrawer, StudioLedgerTable, StudioPageHeader } from './ui';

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

type RuleCategoryFilter = 'all' | 'relational' | 'workflows' | 'constraints' | 'statistical';

const STARTER_CHIPS: Array<{ id: ComposerPatternId; label: string }> = [
  { id: 'cardinality', label: 'Child Count' },
  { id: 'lifecycle', label: 'Step History' },
  { id: 'split', label: 'Exact Total' },
  { id: 'intervals', label: 'No Overlap' },
  { id: 'unique', label: 'No Duplicates' },
];

function classifySummaryGroup(sectionId: BusinessRuleSectionId): RuleCategoryFilter {
  if (sectionId === 'cardinality' || sectionId === 'splits' || sectionId === 'scoped-fk' || sectionId === 'hierarchy') {
    return 'relational';
  }
  if (sectionId === 'lifecycle' || sectionId === 'state-machine') return 'workflows';
  if (
    sectionId === 'linked-columns' ||
    sectionId === 'null-groups' ||
    sectionId === 'time-series' ||
    sectionId === 'cat-deps'
  ) {
    return 'statistical';
  }
  return 'constraints';
}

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
  const [composerOpen, setComposerOpen] = useState(false);
  const [composerPattern, setComposerPattern] = useState<ComposerPatternId>('cardinality');
  const [composerSession, setComposerSession] = useState(0);
  const [ruleSearch, setRuleSearch] = useState('');
  const [categoryFilter, setCategoryFilter] = useState<RuleCategoryFilter>('all');

  // Slide-over rule editor drawer (keeps user right inside Rules & Gates!)
  const [drawerTarget, setDrawerTarget] = useState<{
    tableKey: string;
    sectionId: BusinessRuleSectionId;
  } | null>(null);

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

  const filteredSummaries = useMemo(() => {
    const q = ruleSearch.trim().toLowerCase();
    return summaries.filter((s) => {
      if (categoryFilter !== 'all' && classifySummaryGroup(s.sectionId) !== categoryFilter) return false;
      if (!q) return true;
      return (
        s.tableLabel.toLowerCase().includes(q) ||
        s.category.toLowerCase().includes(q) ||
        s.summary.toLowerCase().includes(q) ||
        s.detail.toLowerCase().includes(q)
      );
    });
  }, [summaries, ruleSearch, categoryFilter]);

  function openComposer(pattern: ComposerPatternId = 'cardinality') {
    setComposerPattern(pattern);
    setComposerSession((prev) => prev + 1);
    setComposerOpen(true);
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
      <StudioPageHeader
        title="Cross-Table Rules & Lifecycles"
        subtitle="Define real-world invariants that don't exist in SQL DDL — SDG generates 100% legal data on the first pass and auto-verifies 0 violations."
        icon={<ShieldCheck size={16} aria-hidden="true" />}
        badges={
          <Group gap={6} wrap="nowrap">
            <Badge variant="light" color="indigo">
              {summaries.length} active rule{summaries.length === 1 ? '' : 's'}
            </Badge>
            {(config.invariants?.length ?? 0) > 0 && (
              <Badge variant="light" color="teal">
                {config.invariants!.length} CI checks
              </Badge>
            )}
          </Group>
        }
        actions={
          canEdit ? (
            <>
              <Button
                size="xs"
                color="indigo"
                leftSection={<Plus size={13} aria-hidden="true" />}
                onClick={() => openComposer('cardinality')}
              >
                New Business Rule
              </Button>
              {!hideInlineSaveActions && (
                <>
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
                </>
              )}
            </>
          ) : null
        }
      />

      <StudioLedgerTable
        ariaLabel="Configured cross-table business rules"
        isEmpty={summaries.length === 0}
        toolbar={
          summaries.length > 0 ? (
            <Group justify="space-between" wrap="wrap" gap="xs">
              <TextInput
                size="xs"
                w={260}
                aria-label="Search configured business rules"
                placeholder="Search table, pattern, or rule..."
                leftSection={<Search size={13} aria-hidden="true" />}
                value={ruleSearch}
                onChange={(e) => setRuleSearch(e.currentTarget.value)}
              />
              <SegmentedControl
                size="xs"
                value={categoryFilter}
                onChange={(v) => setCategoryFilter(v as RuleCategoryFilter)}
                data={[
                  { value: 'all', label: `All (${summaries.length})` },
                  { value: 'relational', label: 'Relational' },
                  { value: 'workflows', label: 'Workflows' },
                  { value: 'constraints', label: 'Constraints' },
                  { value: 'statistical', label: 'Statistical' },
                ]}
              />
            </Group>
          ) : null
        }
        emptyContent={
          <Group justify="space-between" align="center" wrap="wrap" gap="xs">
            <Group gap={6} wrap="nowrap">
              <Sparkles size={13} color="var(--mantine-color-indigo-5)" aria-hidden="true" />
              <Text size="xs" c="dimmed">
                No cross-table business rules configured yet{canEdit ? ' — start with a common pattern:' : '.'}
              </Text>
            </Group>
            {canEdit && (
              <Group gap={6} wrap="wrap">
                {STARTER_CHIPS.map((chip) => (
                  <Button
                    key={chip.id}
                    size="compact-xs"
                    variant="default"
                    leftSection={<Plus size={11} aria-hidden="true" />}
                    onClick={() => openComposer(chip.id)}
                  >
                    {chip.label}
                  </Button>
                ))}
              </Group>
            )}
          </Group>
        }
      >
        <BusinessRulesLedgerRows
          summaries={filteredSummaries}
          canEdit={canEdit}
          onEditRule={(tableKey, sectionId) => setDrawerTarget({ tableKey, sectionId })}
          onJumpToTable={onJumpToTable}
        />
      </StudioLedgerTable>

      {/* 2-Pane Slide-Over Rule Composer Drawer (860px) */}
      <BusinessRuleComposerDrawer
        opened={composerOpen}
        initialPattern={composerPattern}
        sessionKey={composerSession}
        tables={schema.tables}
        tableByKey={tableByKey}
        config={config}
        onConfigChange={onConfigChange}
        onOpenStatisticalDrawer={(tableKey, sectionId) => setDrawerTarget({ tableKey, sectionId })}
        onClose={() => setComposerOpen(false)}
      />

      {/* Slide-Over Table Rule Editor Drawer (860px) */}
      <StudioDrawer
        opened={Boolean(drawerTarget && drawerTableDef)}
        onClose={() => setDrawerTarget(null)}
        tier="wide"
        title={
          drawerTableDef ? (
            drawerTarget &&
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
              drawerLabel
            )
          ) : (
            'Business Rules'
          )
        }
        icon={<ShieldCheck size={15} aria-hidden="true" />}
        badge={
          <Badge size="xs" variant="light" color="indigo">
            Business Rules
          </Badge>
        }
        headerActions={
          drawerTarget ? (
            <Button
              size="compact-xs"
              variant="subtle"
              color="indigo"
              rightSection={<ArrowRight size={12} aria-hidden="true" />}
              onClick={() => {
                const target = drawerTarget;
                setDrawerTarget(null);
                onJumpToTable(target.tableKey, target.sectionId);
              }}
            >
              Open Full Table
            </Button>
          ) : null
        }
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
      </StudioDrawer>
    </Stack>
  );
}
