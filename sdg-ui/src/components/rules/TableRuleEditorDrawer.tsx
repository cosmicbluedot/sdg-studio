import {
  Badge,
  Button,
  Group,
  ScrollArea,
  Stack,
  Switch,
  Text,
  TextInput,
  ThemeIcon,
  UnstyledButton,
} from '@mantine/core';
import {
  CalendarRange,
  Eye,
  EyeOff,
  GitBranch,
  GitFork,
  KeyRound,
  Layers,
  Link2,
  ListChecks,
  ListTree,
  Percent,
  Search,
  ShieldCheck,
  Split,
  TrendingUp,
  Waypoints,
} from 'lucide-react';
import { type ReactNode, useMemo, useState } from 'react';
import type {
  BusinessInvariantConfig,
  ForeignKeyDef,
  PreviewResponse,
  ProjectConfig,
  TableConfig,
  TableDef,
} from '../../types';
import { CategoricalDependenciesEditor, NullGroupsEditor, TimeSeriesDriftsEditor } from '../AdvancedStatsRulesEditors';
import type { BusinessRuleSectionId } from '../BusinessRulesPanel';
import { LinkedColumnsEditor } from '../LinkedColumnsEditor';
import { RULE_GUIDE_META, RuleExamplePopover } from '../RuleExamplePopover';
import { StudioDrawer } from '../ui';
import type { ParentColumnSource } from '../VisualConditionBuilder';
import {
  CardinalityRuleAccordion,
  RowConstraintsAccordions,
  SelfRefHierarchyAccordion,
} from './ConstraintsAndHierarchyAccordions';
import { LifecycleRuleAccordion } from './LifecycleRuleAccordion';
import type { RuleRowSummary } from './ruleOverviewSummaries';
import { SplitsAndIntervalsAccordions } from './SplitsAndIntervalsAccordions';
import { StateMachineRuleAccordion } from './StateMachineRuleAccordion';
import { TableActiveRulesOverview } from './TableActiveRulesOverview';
import { TableRulePreviewCard } from './TableRulePreviewCard';
import { TABLE_RULE_GROUPS, type TableRuleSectionMeta } from './tableRuleLedgerHelpers';

const SECTION_ICONS: Record<BusinessRuleSectionId, ReactNode> = {
  cardinality: <Layers size={13} aria-hidden="true" />,
  splits: <Percent size={13} aria-hidden="true" />,
  'scoped-fk': <Link2 size={13} aria-hidden="true" />,
  lifecycle: <Waypoints size={13} aria-hidden="true" />,
  'state-machine': <GitBranch size={13} aria-hidden="true" />,
  intervals: <CalendarRange size={13} aria-hidden="true" />,
  xor: <Split size={13} aria-hidden="true" />,
  unique: <KeyRound size={13} aria-hidden="true" />,
  'row-rules': <ListChecks size={13} aria-hidden="true" />,
  'linked-columns': <Link2 size={13} aria-hidden="true" />,
  'null-groups': <EyeOff size={13} aria-hidden="true" />,
  'time-series': <TrendingUp size={13} aria-hidden="true" />,
  'cat-deps': <ListTree size={13} aria-hidden="true" />,
  hierarchy: <GitFork size={13} aria-hidden="true" />,
};

export interface TableRuleEditorSharedProps {
  workspace?: string;
  projectConfig?: ProjectConfig;
  table: TableDef;
  tableKey: string;
  allTables: TableDef[];
  tableConfig: TableConfig;
  canEdit: boolean;
  hasParentFks: boolean;
  externalParentFks: ForeignKeyDef[];
  parentTableOptions: string[];
  drivingParentKey: string | null;
  drivingParentName?: string;
  columnOptions: string[];
  nullableColumnOptions: string[];
  dateColumnOptions: string[];
  numericColumnOptions: string[];
  parentColumnOptions: string[];
  parentNumericColumnOptions: string[];
  parentSources: ParentColumnSource[];
  anchorDropdownData: { value: string; label: string }[];
  eligibleSections: TableRuleSectionMeta[];
  sectionCounts: Record<BusinessRuleSectionId, number>;
  selectedSection: BusinessRuleSectionId;
  onSelectSection: (section: BusinessRuleSectionId) => void;
  activeRuleRows?: RuleRowSummary[];
  preferOverview?: boolean;
  autoVerify: boolean;
  onAutoVerifyChange: (val: boolean) => void;
  onUpdateTableConfig: (patch: Partial<TableConfig>) => void;
  onAddInvariant?: (inv: BusinessInvariantConfig) => void;
  onShowUndoDelete: (label: string, restorePatch: Partial<TableConfig>) => void;
  rulePreview: PreviewResponse | null;
  rulePreviewLoading: boolean;
  rulePreviewError: string | null;
  onRunRulePreview: () => void;
  onClearRulePreview: () => void;
}

export function TableRuleTwoPaneBody(props: TableRuleEditorSharedProps) {
  const {
    projectConfig,
    table,
    tableKey,
    allTables,
    tableConfig,
    canEdit,
    hasParentFks,
    externalParentFks,
    parentTableOptions,
    drivingParentKey,
    drivingParentName,
    columnOptions,
    nullableColumnOptions,
    dateColumnOptions,
    numericColumnOptions,
    parentColumnOptions,
    parentNumericColumnOptions,
    parentSources,
    anchorDropdownData,
    eligibleSections,
    sectionCounts,
    selectedSection,
    onSelectSection,
    activeRuleRows = [],
    preferOverview = false,
    autoVerify,
    onUpdateTableConfig,
    onAddInvariant,
    onShowUndoDelete,
    rulePreview,
    rulePreviewLoading,
    rulePreviewError,
    onRunRulePreview,
    onClearRulePreview,
  } = props;

  const [patternSearch, setPatternSearch] = useState('');
  const [showingOverview, setShowingOverview] = useState<boolean>(() =>
    Boolean(preferOverview && activeRuleRows.length > 0)
  );

  const filteredSections = useMemo(() => {
    const q = patternSearch.trim().toLowerCase();
    if (!q) return eligibleSections;
    return eligibleSections.filter(
      (sec) =>
        RULE_GUIDE_META[sec.guideId].title.toLowerCase().includes(q) ||
        sec.summary.toLowerCase().includes(q) ||
        sec.group.toLowerCase().includes(q)
    );
  }, [eligibleSections, patternSearch]);

  const activeMeta = eligibleSections.find((s) => s.id === selectedSection) ?? eligibleSections[0] ?? null;
  const activeSection = activeMeta?.id ?? selectedSection;
  const isOverviewActive = showingOverview && activeRuleRows.length > 0;

  return (
    <Group align="stretch" gap="md" wrap="nowrap" style={{ flex: 1, minHeight: 0 }}>
      {/* Left Pattern Picker Rail (full height) */}
      <Stack
        gap="xs"
        w={248}
        style={{
          flexShrink: 0,
          minHeight: 0,
          borderRight: '1px solid var(--sdg-border)',
          paddingRight: 'var(--mantine-spacing-sm)',
        }}
      >
        {activeRuleRows.length > 0 && (
          <UnstyledButton
            type="button"
            aria-pressed={isOverviewActive}
            onClick={() => setShowingOverview(true)}
            style={{
              padding: '8px 10px',
              borderRadius: 'var(--mantine-radius-sm)',
              border: `1px solid ${isOverviewActive ? 'var(--mantine-color-indigo-5)' : 'var(--sdg-border)'}`,
              background: isOverviewActive ? 'var(--mantine-color-indigo-light)' : 'var(--sdg-surface-subtle)',
              textAlign: 'left',
            }}
          >
            <Group justify="space-between" wrap="nowrap" gap={6}>
              <Group gap={6} wrap="nowrap" style={{ minWidth: 0 }}>
                <ShieldCheck size={13} color="var(--mantine-color-indigo-6)" aria-hidden="true" />
                <Text size="xs" fw={700} truncate>
                  Active on Table
                </Text>
              </Group>
              <Badge size="xs" variant="filled" color="indigo" style={{ flexShrink: 0 }}>
                {activeRuleRows.length}
              </Badge>
            </Group>
          </UnstyledButton>
        )}
        <TextInput
          size="xs"
          aria-label="Filter table rule patterns"
          placeholder={`Filter ${eligibleSections.length} patterns...`}
          leftSection={<Search size={12} aria-hidden="true" />}
          value={patternSearch}
          onChange={(e) => setPatternSearch(e.currentTarget.value)}
        />
        <ScrollArea style={{ flex: 1, minHeight: 0 }} offsetScrollbars>
          <Stack gap="sm">
            {TABLE_RULE_GROUPS.map((group) => {
              const items = filteredSections.filter((s) => s.group === group);
              if (items.length === 0) return null;
              return (
                <Stack key={group} gap={4}>
                  <Text size="10px" fw={700} tt="uppercase" c="dimmed" style={{ letterSpacing: '0.06em' }}>
                    {group}
                  </Text>
                  {items.map((sec) => {
                    const isActive = !isOverviewActive && sec.id === activeSection;
                    const count = sectionCounts[sec.id] ?? 0;
                    return (
                      <UnstyledButton
                        key={sec.id}
                        type="button"
                        aria-pressed={isActive}
                        onClick={() => {
                          setShowingOverview(false);
                          onSelectSection(sec.id);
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
                            color={isActive ? 'indigo' : sec.color}
                            style={{ flexShrink: 0, marginTop: 1 }}
                          >
                            {SECTION_ICONS[sec.id]}
                          </ThemeIcon>
                          <div style={{ minWidth: 0, flex: 1 }}>
                            <Group justify="space-between" wrap="nowrap" gap={4}>
                              <Text size="xs" fw={isActive ? 700 : 600} truncate>
                                {RULE_GUIDE_META[sec.guideId].title}
                              </Text>
                              {count > 0 && (
                                <Badge size="xs" variant="filled" color="indigo" style={{ flexShrink: 0 }}>
                                  {count}
                                </Badge>
                              )}
                            </Group>
                            <Text size="11px" c="dimmed" lineClamp={2}>
                              {sec.summary}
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

      {/* Right Live Editor Pane (scrolls independently across full height) */}
      <Stack gap="sm" style={{ flex: 1, minWidth: 0, minHeight: 0, overflowY: 'auto', paddingRight: 2 }}>
        <TableRulePreviewCard
          tableName={table.id.name}
          preview={rulePreview}
          loading={rulePreviewLoading}
          error={rulePreviewError}
          onRefresh={onRunRulePreview}
          onClose={onClearRulePreview}
        />

        {/* Section-specific live editor (or Active on Table overview) */}
        {isOverviewActive ? (
          <TableActiveRulesOverview
            tableName={table.id.name}
            rows={activeRuleRows}
            canEdit={canEdit}
            onEditSection={(secId) => {
              setShowingOverview(false);
              onSelectSection(secId);
            }}
            onAddFirstRule={() => setShowingOverview(false)}
          />
        ) : activeSection === 'linked-columns' ||
          activeSection === 'null-groups' ||
          activeSection === 'time-series' ||
          activeSection === 'cat-deps' ? (
          <Stack gap="sm">
            {activeMeta && (
              <div>
                <Group gap="xs">
                  <Text size="sm" fw={700}>
                    {RULE_GUIDE_META[activeMeta.guideId].title}
                  </Text>
                  <Badge size="xs" variant="light" color="gray">
                    {activeMeta.group}
                  </Badge>
                  <RuleExamplePopover ruleId={activeMeta.guideId} size="sm" />
                </Group>
                <Text size="xs" c="dimmed" mt={2}>
                  {activeMeta.summary}
                </Text>
              </div>
            )}
            {activeSection === 'linked-columns' && (
              <LinkedColumnsEditor
                table={table}
                allTables={allTables}
                projectConfig={projectConfig}
                tableConfig={tableConfig}
                canEdit={canEdit}
                onUpdate={(next) => onUpdateTableConfig({ linkedColumns: next })}
              />
            )}
            {activeSection === 'null-groups' && (
              <NullGroupsEditor
                table={table}
                tableConfig={tableConfig}
                canEdit={canEdit}
                onUpdate={(next) => onUpdateTableConfig({ nullGroups: next })}
              />
            )}
            {activeSection === 'time-series' && (
              <TimeSeriesDriftsEditor
                table={table}
                allTables={allTables}
                tableConfig={tableConfig}
                canEdit={canEdit}
                onUpdate={(next) => onUpdateTableConfig({ timeSeriesDrifts: next })}
              />
            )}
            {activeSection === 'cat-deps' && (
              <CategoricalDependenciesEditor
                table={table}
                allTables={allTables}
                tableConfig={tableConfig}
                canEdit={canEdit}
                onUpdate={(next) => onUpdateTableConfig({ categoricalDependencies: next })}
              />
            )}
          </Stack>
        ) : (
          <Stack gap="sm">
            {activeSection === 'cardinality' && hasParentFks && (
              <CardinalityRuleAccordion
                frameless
                tableName={table.id.name}
                tableKey={tableKey}
                pcrRules={tableConfig.parentCardinalityRules ?? []}
                existingParentTable={tableConfig.parentTable}
                drivingParentKey={drivingParentKey}
                columnOptions={columnOptions}
                parentColumnOptions={parentColumnOptions}
                parentSources={parentSources}
                canEdit={canEdit}
                autoVerify={autoVerify}
                onUpdateTableConfig={onUpdateTableConfig}
                onAddInvariant={onAddInvariant}
                onShowUndoDelete={onShowUndoDelete}
              />
            )}
            {activeSection === 'lifecycle' && hasParentFks && (
              <LifecycleRuleAccordion
                frameless
                lifecycle={tableConfig.lifecycleChain}
                canEdit={canEdit}
                parentTableOptions={parentTableOptions}
                drivingParentKey={drivingParentKey}
                columnOptions={columnOptions}
                dateColumnOptions={dateColumnOptions}
                parentColumnOptions={parentColumnOptions}
                parentSources={parentSources}
                anchorDropdownData={anchorDropdownData}
                onUpdateTableConfig={onUpdateTableConfig}
                onShowUndoDelete={onShowUndoDelete}
              />
            )}
            {activeSection === 'state-machine' && hasParentFks && (
              <StateMachineRuleAccordion
                frameless
                tableName={table.id.name}
                tableKey={tableKey}
                stateMachine={tableConfig.stateMachine}
                canEdit={canEdit}
                autoVerify={autoVerify}
                parentTableOptions={parentTableOptions}
                drivingParentKey={drivingParentKey}
                columnOptions={columnOptions}
                dateColumnOptions={dateColumnOptions}
                parentColumnOptions={parentColumnOptions}
                parentSources={parentSources}
                anchorDropdownData={anchorDropdownData}
                onUpdateTableConfig={onUpdateTableConfig}
                onAddInvariant={onAddInvariant}
                onShowUndoDelete={onShowUndoDelete}
              />
            )}
            {(activeSection === 'splits' || activeSection === 'scoped-fk' || activeSection === 'intervals') && (
              <SplitsAndIntervalsAccordions
                framelessSection={activeSection}
                tableKey={tableKey}
                allTables={allTables}
                hasParentFks={hasParentFks}
                externalParentFks={externalParentFks}
                drivingParentKey={drivingParentKey}
                drivingParentName={drivingParentName}
                columnOptions={columnOptions}
                numericColumnOptions={numericColumnOptions}
                dateColumnOptions={dateColumnOptions}
                parentNumericColumnOptions={parentNumericColumnOptions}
                anchorDropdownData={anchorDropdownData}
                siblingSplits={tableConfig.siblingSplits ?? []}
                scopedFks={tableConfig.scopedForeignKeys ?? []}
                nonOverlappingRanges={tableConfig.nonOverlappingRanges ?? []}
                canEdit={canEdit}
                autoVerify={autoVerify}
                onUpdateTableConfig={onUpdateTableConfig}
                onAddInvariant={onAddInvariant}
                onShowUndoDelete={onShowUndoDelete}
              />
            )}
            {(activeSection === 'xor' || activeSection === 'unique' || activeSection === 'row-rules') && (
              <RowConstraintsAccordions
                framelessSection={activeSection}
                tableKey={tableKey}
                columnOptions={columnOptions}
                nullableColumnOptions={nullableColumnOptions}
                exclusiveGroups={tableConfig.exclusiveGroups ?? []}
                logicalUniques={tableConfig.logicalUniqueKeys ?? []}
                rowInvariants={tableConfig.rowInvariants ?? []}
                canEdit={canEdit}
                autoVerify={autoVerify}
                onUpdateTableConfig={onUpdateTableConfig}
                onAddInvariant={onAddInvariant}
                onShowUndoDelete={onShowUndoDelete}
              />
            )}
            {activeSection === 'hierarchy' && (
              <SelfRefHierarchyAccordion
                frameless
                selfRef={tableConfig.selfRefHierarchy}
                canEdit={canEdit}
                onUpdateTableConfig={onUpdateTableConfig}
                onShowUndoDelete={onShowUndoDelete}
              />
            )}
          </Stack>
        )}
      </Stack>
    </Group>
  );
}

interface TableRuleEditorDrawerProps extends TableRuleEditorSharedProps {
  opened: boolean;
  onClose: () => void;
}

export function TableRuleEditorDrawer(props: TableRuleEditorDrawerProps) {
  const {
    opened,
    onClose,
    workspace,
    tableKey,
    hasParentFks,
    eligibleSections,
    canEdit,
    onAddInvariant,
    autoVerify,
    onAutoVerifyChange,
    rulePreviewLoading,
    onRunRulePreview,
  } = props;

  return (
    <StudioDrawer
      opened={opened}
      onClose={onClose}
      tier="wide"
      fillHeight
      title={`Table Business Rules — ${tableKey}`}
      subtitle="Pick a rule pattern on the left to add, edit, or inspect rules on this table."
      icon={<ShieldCheck size={16} color="var(--mantine-color-indigo-6)" aria-hidden="true" />}
      badge={
        <Badge size="xs" variant="light" color="gray">
          {hasParentFks ? 'Child table' : 'Root table'} · {eligibleSections.length} patterns
        </Badge>
      }
      headerActions={
        canEdit && onAddInvariant ? (
          <Switch
            size="xs"
            checked={autoVerify}
            onChange={(e) => onAutoVerifyChange(e.currentTarget.checked)}
            label="Auto-verify"
          />
        ) : null
      }
      footer={
        <Group justify="space-between" w="100%" wrap="wrap" gap="xs">
          {workspace ? (
            <Button
              size="xs"
              variant="default"
              leftSection={<Eye size={13} aria-hidden="true" />}
              loading={rulePreviewLoading}
              onClick={onRunRulePreview}
            >
              Test &amp; Preview Rows
            </Button>
          ) : (
            <span />
          )}
          <Button size="xs" color="indigo" onClick={onClose}>
            Done
          </Button>
        </Group>
      }
    >
      <TableRuleTwoPaneBody {...props} />
    </StudioDrawer>
  );
}
