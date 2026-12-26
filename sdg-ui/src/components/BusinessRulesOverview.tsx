import { Badge, Button, Group, SegmentedControl, Stack, Text, TextInput, Title } from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { Plus, RotateCcw, Save, Search, ShieldCheck, Sparkles } from 'lucide-react';
import { useCallback, useMemo, useState } from 'react';
import { formatTableId, type ProjectConfig, type SchemaResponse, type TableDef } from '../types';
import type { BusinessRuleSectionId } from './BusinessRulesPanel';
import { BusinessRuleComposerDrawer, type ComposerPatternId } from './rules/BusinessRuleComposerDrawer';
import { BusinessRulesLedgerRows } from './rules/BusinessRulesLedgerRows';
import { buildRuleSummaries } from './rules/ruleOverviewSummaries';
import { WorkspaceTableRulesDrawer } from './rules/WorkspaceTableRulesDrawer';
import { StudioLedgerTable, StudioPageHeader } from './ui';

interface BusinessRulesOverviewProps {
  workspace: string;
  schema: SchemaResponse;
  config: ProjectConfig;
  isDirty: boolean;
  canEdit?: boolean;
  compactHeader?: boolean;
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
  if (
    sectionId === 'cardinality' ||
    sectionId === 'splits' ||
    sectionId === 'scoped-fk' ||
    sectionId === 'hierarchy' ||
    sectionId === 'polymorphic-fk' ||
    sectionId === 'dag-edges' ||
    sectionId === 'state-accumulators'
  ) {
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
  compactHeader = false,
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

  const handleSave = async () => {
    setSaving(true);
    try {
      await onSaveConfig(config);
    } finally {
      setSaving(false);
    }
  };

  const headerBadges = (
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
  );

  const headerActions = canEdit ? (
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
          <Button size="xs" leftSection={<Save size={13} />} loading={saving} disabled={!isDirty} onClick={handleSave}>
            Save Changes
          </Button>
        </>
      )}
    </>
  ) : null;

  return (
    <Stack gap="md">
      {compactHeader ? (
        <Group justify="space-between" align="center" wrap="wrap" gap="xs">
          <Group gap="xs" wrap="wrap">
            <Title order={5} fz="sm" fw={600}>
              Cross-Table Rules &amp; Lifecycles
            </Title>
            {headerBadges}
          </Group>
          <Group gap="xs" wrap="nowrap">
            {headerActions}
          </Group>
        </Group>
      ) : (
        <StudioPageHeader
          title="Cross-Table Rules & Lifecycles"
          subtitle="Define real-world invariants that don't exist in SQL DDL — SDG generates 100% legal data on the first pass and auto-verifies 0 violations."
          icon={<ShieldCheck size={16} aria-hidden="true" />}
          badges={headerBadges}
          actions={headerActions}
        />
      )}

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

      {/* Shared Slide-Over Table Rule Editor Drawer (860px) with grouped table switcher & ↑/↓ stepper */}
      <WorkspaceTableRulesDrawer
        opened={Boolean(drawerTarget)}
        workspace={workspace}
        tables={schema.tables}
        allTables={schema.tables}
        activeTableKey={drawerTarget?.tableKey ?? null}
        initialSection={drawerTarget?.sectionId ?? null}
        config={config}
        isDirty={isDirty}
        canEdit={canEdit}
        onSelectActiveTable={(nextKey) =>
          setDrawerTarget({ tableKey: nextKey, sectionId: drawerTarget?.sectionId ?? 'cardinality' })
        }
        onConfigChange={onConfigChange}
        onSaveConfig={onSaveConfig}
        onOpenFullTable={(fq, sec) => {
          setDrawerTarget(null);
          onJumpToTable(fq, sec ?? undefined);
        }}
        onClose={() => setDrawerTarget(null)}
      />
    </Stack>
  );
}
