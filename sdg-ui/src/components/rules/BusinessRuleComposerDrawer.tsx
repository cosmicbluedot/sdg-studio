import {
  Badge,
  Button,
  Group,
  ScrollArea,
  Select,
  Stack,
  Text,
  TextInput,
  ThemeIcon,
  UnstyledButton,
} from '@mantine/core';
import {
  ArrowRight,
  Calendar,
  EyeOff,
  GitBranch,
  GitFork,
  KeyRound,
  Link2,
  ListTree,
  Percent,
  Plus,
  Search,
  Split,
  TrendingUp,
  Workflow,
} from 'lucide-react';
import { type ReactNode, useMemo, useState } from 'react';
import { formatSqlTableName, formatTableId, type ProjectConfig, type TableConfig, type TableDef } from '../../types';
import { CategoricalDependenciesEditor, NullGroupsEditor, TimeSeriesDriftsEditor } from '../AdvancedStatsRulesEditors';
import type { BusinessRuleSectionId } from '../BusinessRulesPanel';
import { LinkedColumnsEditor } from '../LinkedColumnsEditor';
import { RULE_GUIDE_META, RuleExamplePopover, type RuleGuideId } from '../RuleExamplePopover';
import { StudioDrawer } from '../ui';
import { RuleWizardForm } from './RuleWizardModal';
import { resolveTableConfigKey, type WizardRuleKind } from './ruleOverviewSummaries';

export type ComposerPatternId = WizardRuleKind | 'linked-columns' | 'null-groups' | 'time-series' | 'cat-deps';

interface PatternCatalogItem {
  id: ComposerPatternId;
  guideId: RuleGuideId;
  group: 'Relational' | 'Workflows' | 'Constraints' | 'Statistical';
  summary: string;
  color: string;
  icon: ReactNode;
  isStatistical?: boolean;
}

const PATTERN_CATALOG: PatternCatalogItem[] = [
  {
    id: 'cardinality',
    guideId: 'cardinality',
    group: 'Relational',
    summary: 'Vary child row counts by parent value (e.g., Enterprise → 3–6 seats).',
    color: 'indigo',
    icon: <GitBranch size={13} aria-hidden="true" />,
  },
  {
    id: 'split',
    guideId: 'splits',
    group: 'Relational',
    summary: 'Make sibling rows sum to 100%, match a parent total, or balance Debits = Credits.',
    color: 'gray',
    icon: <Percent size={13} aria-hidden="true" />,
  },
  {
    id: 'scoped-fk',
    guideId: 'scoped-fk',
    group: 'Relational',
    summary: 'Restrict FKs to records with the same owner or tenant (e.g., same org_id).',
    color: 'gray',
    icon: <Link2 size={13} aria-hidden="true" />,
  },
  {
    id: 'lifecycle',
    guideId: 'lifecycle',
    group: 'Workflows',
    summary: 'Linear step-by-step events with increasing dates (Created → Upgraded → Closed).',
    color: 'indigo',
    icon: <Workflow size={13} aria-hidden="true" />,
  },
  {
    id: 'state-machine',
    guideId: 'state-machine',
    group: 'Workflows',
    summary: 'Branching or looping statuses (Submitted → Review → Approved / Rejected).',
    color: 'gray',
    icon: <GitFork size={13} aria-hidden="true" />,
  },
  {
    id: 'intervals',
    guideId: 'intervals',
    group: 'Constraints',
    summary: 'Conflict-free bookings, shifts, or effective-date windows with capacity caps.',
    color: 'orange',
    icon: <Calendar size={13} aria-hidden="true" />,
  },
  {
    id: 'xor',
    guideId: 'xor',
    group: 'Constraints',
    summary: 'Fill only 1 column per row and keep the rest NULL (Bank Account OR Card).',
    color: 'orange',
    icon: <Split size={13} aria-hidden="true" />,
  },
  {
    id: 'unique',
    guideId: 'unique',
    group: 'Constraints',
    summary: 'Prevent duplicate combinations across all rows or under a filter condition.',
    color: 'gray',
    icon: <KeyRound size={13} aria-hidden="true" />,
  },
  {
    id: 'linked-columns',
    guideId: 'linked-columns',
    group: 'Statistical',
    summary: 'Correlate numeric or date curves within a table or across parent → child.',
    color: 'indigo',
    icon: <Link2 size={13} aria-hidden="true" />,
    isStatistical: true,
  },
  {
    id: 'null-groups',
    guideId: 'null-groups',
    group: 'Statistical',
    summary: 'Keep optional columns all NULL together or all populated together.',
    color: 'gray',
    icon: <EyeOff size={13} aria-hidden="true" />,
    isStatistical: true,
  },
  {
    id: 'time-series',
    guideId: 'time-series',
    group: 'Statistical',
    summary: 'Evolve balances, MRR, or metrics smoothly per entity via AR(1) or random walk.',
    color: 'gray',
    icon: <TrendingUp size={13} aria-hidden="true" />,
    isStatistical: true,
  },
  {
    id: 'cat-deps',
    guideId: 'cat-deps',
    group: 'Statistical',
    summary: 'Pick weighted category outcomes conditioned on other columns or parent fields.',
    color: 'gray',
    icon: <ListTree size={13} aria-hidden="true" />,
    isStatistical: true,
  },
];

const PATTERN_GROUPS: Array<PatternCatalogItem['group']> = ['Relational', 'Workflows', 'Constraints', 'Statistical'];

function pickDefaultStatTable(pattern: ComposerPatternId, tables: TableDef[]): string | null {
  if (tables.length === 0) return null;
  if (pattern === 'linked-columns') {
    const t =
      tables.find(
        (tbl) =>
          tbl.columns.filter((c) =>
            ['INTEGER', 'BIGINT', 'DECIMAL', 'DOUBLE', 'DATE', 'TIMESTAMP'].includes(c.logicalType)
          ).length >= 2
      ) ?? tables[0];
    return formatTableId(t.id);
  }
  if (pattern === 'null-groups') {
    const t = tables.find((tbl) => tbl.columns.filter((c) => c.nullable).length >= 2) ?? tables[0];
    return formatTableId(t.id);
  }
  if (pattern === 'time-series') {
    const t =
      tables.find((tbl) =>
        tbl.columns.some((c) => ['INTEGER', 'BIGINT', 'DECIMAL', 'DOUBLE'].includes(c.logicalType))
      ) ?? tables[0];
    return formatTableId(t.id);
  }
  const t = tables.find((tbl) => tbl.columns.length >= 2) ?? tables[0];
  return formatTableId(t.id);
}

interface BusinessRuleComposerDrawerProps {
  opened: boolean;
  initialPattern: ComposerPatternId;
  sessionKey: number;
  tables: TableDef[];
  tableByKey: Map<string, TableDef>;
  config: ProjectConfig;
  onConfigChange: (updated: ProjectConfig) => void;
  onOpenStatisticalDrawer: (tableKey: string, sectionId: BusinessRuleSectionId) => void;
  onClose: () => void;
}

export function BusinessRuleComposerDrawer({
  opened,
  initialPattern,
  sessionKey,
  tables,
  tableByKey,
  config,
  onConfigChange,
  onOpenStatisticalDrawer,
  onClose,
}: BusinessRuleComposerDrawerProps) {
  const [selectedPattern, setSelectedPattern] = useState<ComposerPatternId>(initialPattern);
  const [patternSearch, setPatternSearch] = useState('');
  const [statTableKey, setStatTableKey] = useState<string | null>(() => pickDefaultStatTable(initialPattern, tables));

  // Sync pattern when drawer opens with a new sessionKey
  const [lastSession, setLastSession] = useState(sessionKey);
  if (sessionKey !== lastSession) {
    setLastSession(sessionKey);
    setSelectedPattern(initialPattern);
    setPatternSearch('');
    setStatTableKey(pickDefaultStatTable(initialPattern, tables));
  }

  const activeItem = useMemo(
    () => PATTERN_CATALOG.find((p) => p.id === selectedPattern) ?? PATTERN_CATALOG[0],
    [selectedPattern]
  );

  const filteredPatterns = useMemo(() => {
    const q = patternSearch.trim().toLowerCase();
    if (!q) return PATTERN_CATALOG;
    return PATTERN_CATALOG.filter(
      (p) =>
        RULE_GUIDE_META[p.guideId].title.toLowerCase().includes(q) ||
        p.summary.toLowerCase().includes(q) ||
        p.group.toLowerCase().includes(q)
    );
  }, [patternSearch]);

  const statTableDef = statTableKey ? (tableByKey.get(statTableKey) ?? null) : null;
  const statTableCfgKey =
    statTableDef && statTableKey
      ? resolveTableConfigKey(config, statTableKey, formatSqlTableName(statTableDef.id), statTableDef.id.name)
      : '';
  const statTableCfg: TableConfig = (statTableCfgKey ? config.tables?.[statTableCfgKey] : undefined) ?? {
    mode: 'GENERATE',
    columns: {},
  };

  function updateStatTableConfig(patch: Partial<TableConfig>) {
    if (!statTableCfgKey) return;
    onConfigChange({
      ...config,
      tables: {
        ...(config.tables ?? {}),
        [statTableCfgKey]: { ...statTableCfg, ...patch },
      },
    });
  }

  const tableOptions = useMemo(
    () => tables.map((t) => ({ value: formatTableId(t.id), label: formatSqlTableName(t.id) })),
    [tables]
  );

  return (
    <StudioDrawer
      opened={opened}
      onClose={onClose}
      tier="wide"
      fillHeight
      title="New Business Rule"
      subtitle="Pick a real-world invariant pattern on the left and configure it on the right."
      icon={<Plus size={16} aria-hidden="true" />}
    >
      <Group align="stretch" gap="md" wrap="nowrap" style={{ flex: 1, minHeight: 0 }}>
        {/* Left Pattern Picker Rail */}
        <Stack
          gap="xs"
          w={252}
          style={{
            flexShrink: 0,
            minHeight: 0,
            borderRight: '1px solid var(--sdg-border)',
            paddingRight: 'var(--mantine-spacing-sm)',
          }}
        >
          <TextInput
            size="xs"
            aria-label="Filter rule patterns"
            placeholder="Filter 12 patterns..."
            leftSection={<Search size={12} aria-hidden="true" />}
            value={patternSearch}
            onChange={(e) => setPatternSearch(e.currentTarget.value)}
          />
          <ScrollArea style={{ flex: 1, minHeight: 0 }} offsetScrollbars>
            <Stack gap="sm">
              {PATTERN_GROUPS.map((group) => {
                const items = filteredPatterns.filter((p) => p.group === group);
                if (items.length === 0) return null;
                return (
                  <Stack key={group} gap={4}>
                    <Text size="10px" fw={700} tt="uppercase" c="dimmed" style={{ letterSpacing: '0.06em' }}>
                      {group}
                    </Text>
                    {items.map((item) => {
                      const isActive = item.id === activeItem.id;
                      return (
                        <UnstyledButton
                          key={item.id}
                          type="button"
                          aria-pressed={isActive}
                          onClick={() => {
                            setSelectedPattern(item.id);
                            if (item.isStatistical) {
                              setStatTableKey(pickDefaultStatTable(item.id, tables));
                            }
                          }}
                          style={{
                            padding: '8px 10px',
                            borderRadius: 'var(--mantine-radius-sm)',
                            border: `1px solid ${isActive ? 'var(--mantine-color-indigo-5)' : 'transparent'}`,
                            background: isActive ? 'var(--mantine-color-indigo-light)' : 'transparent',
                            textAlign: 'left',
                          }}
                        >
                          <Group gap={8} wrap="nowrap" align="flex-start">
                            <ThemeIcon
                              size="sm"
                              variant="light"
                              color={isActive ? 'indigo' : item.color}
                              style={{ flexShrink: 0, marginTop: 1 }}
                            >
                              {item.icon}
                            </ThemeIcon>
                            <div style={{ minWidth: 0 }}>
                              <Text size="xs" fw={isActive ? 700 : 600} truncate>
                                {RULE_GUIDE_META[item.guideId].title}
                              </Text>
                              <Text size="11px" c="dimmed" lineClamp={2}>
                                {item.summary}
                              </Text>
                            </div>
                          </Group>
                        </UnstyledButton>
                      );
                    })}
                  </Stack>
                );
              })}
            </Stack>
          </ScrollArea>
        </Stack>

        {/* Right Live Configuration Form */}
        <Stack gap="sm" style={{ flex: 1, minWidth: 0, minHeight: 0, overflowY: 'auto', paddingRight: 2 }}>
          <Group justify="space-between" align="center" wrap="wrap" gap="xs">
            <Group gap="xs">
              <Text size="sm" fw={700}>
                {RULE_GUIDE_META[activeItem.guideId].title}
              </Text>
              <Badge size="xs" variant="light" color="gray">
                {activeItem.group}
              </Badge>
              <RuleExamplePopover ruleId={activeItem.guideId} size="sm" />
            </Group>
          </Group>
          <Text size="xs" c="dimmed" mt={-6}>
            {activeItem.summary}
          </Text>

          {activeItem.isStatistical ? (
            <Stack gap="sm" mt="xs">
              <Select
                size="xs"
                searchable
                label="Target Table"
                placeholder="Select table"
                data={tableOptions}
                value={statTableKey}
                onChange={setStatTableKey}
              />
              {statTableDef && activeItem.id === 'linked-columns' && (
                <LinkedColumnsEditor
                  table={statTableDef}
                  allTables={tables}
                  projectConfig={config}
                  tableConfig={statTableCfg}
                  canEdit
                  onUpdate={(next) => updateStatTableConfig({ linkedColumns: next })}
                />
              )}
              {statTableDef && activeItem.id === 'null-groups' && (
                <NullGroupsEditor
                  table={statTableDef}
                  tableConfig={statTableCfg}
                  canEdit
                  onUpdate={(next) => updateStatTableConfig({ nullGroups: next })}
                />
              )}
              {statTableDef && activeItem.id === 'time-series' && (
                <TimeSeriesDriftsEditor
                  table={statTableDef}
                  allTables={tables}
                  tableConfig={statTableCfg}
                  canEdit
                  onUpdate={(next) => updateStatTableConfig({ timeSeriesDrifts: next })}
                />
              )}
              {statTableDef && activeItem.id === 'cat-deps' && (
                <CategoricalDependenciesEditor
                  table={statTableDef}
                  allTables={tables}
                  tableConfig={statTableCfg}
                  canEdit
                  onUpdate={(next) => updateStatTableConfig({ categoricalDependencies: next })}
                />
              )}
              <Group justify="space-between" mt="sm" wrap="wrap" gap="xs">
                <Button
                  size="xs"
                  variant="subtle"
                  color="indigo"
                  rightSection={<ArrowRight size={13} aria-hidden="true" />}
                  disabled={!statTableKey}
                  onClick={() => {
                    if (!statTableKey) return;
                    onClose();
                    onOpenStatisticalDrawer(statTableKey, activeItem.id as BusinessRuleSectionId);
                  }}
                >
                  Open Full Table Inspector
                </Button>
                <Button size="xs" color="indigo" onClick={onClose}>
                  Done
                </Button>
              </Group>
            </Stack>
          ) : (
            <RuleWizardForm
              key={`${activeItem.id}-${sessionKey}`}
              wizardKind={activeItem.id as WizardRuleKind}
              tables={tables}
              tableByKey={tableByKey}
              config={config}
              onConfigChange={onConfigChange}
              onClose={onClose}
            />
          )}
        </Stack>
      </Group>
    </StudioDrawer>
  );
}
