import { Badge, Button, Code, Group, Select, Stack, Switch, Table, Text } from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { ArrowRight, CheckCircle2, Eye, Pencil, Plus, RotateCcw, ShieldCheck, Trash2 } from 'lucide-react';
import { useCallback, useEffect, useMemo, useState } from 'react';
import { api } from '../api';
import {
  type BusinessInvariantConfig,
  formatSqlTableName,
  formatTableId,
  type PreviewResponse,
  type ProjectConfig,
  type TableConfig,
  type TableDef,
} from '../types';
import { buildAnchorDropdownData } from './rules/ruleAccordionShared';
import { buildRuleSummaries, resolveTableConfigKey } from './rules/ruleOverviewSummaries';
import { TableRuleEditorDrawer, TableRuleTwoPaneBody } from './rules/TableRuleEditorDrawer';
import {
  buildParentColumnSources,
  computeEligibleTableRuleSections,
  countRulesBySection,
} from './rules/tableRuleLedgerHelpers';
import { StudioLedgerTable } from './ui';

export type BusinessRuleSectionId =
  | 'cardinality'
  | 'lifecycle'
  | 'state-machine'
  | 'splits'
  | 'scoped-fk'
  | 'intervals'
  | 'xor'
  | 'unique'
  | 'row-rules'
  | 'linked-columns'
  | 'null-groups'
  | 'time-series'
  | 'cat-deps'
  | 'hierarchy'
  | 'state-accumulators'
  | 'dag-edges'
  | 'polymorphic-fk';

interface BusinessRulesPanelProps {
  workspace?: string;
  projectConfig?: ProjectConfig;
  table: TableDef;
  allTables: TableDef[];
  tableConfig: TableConfig;
  canEdit: boolean;
  /** When true (e.g. inside Rules & Gates Edit Drawer), renders the 2-pane editor directly without nesting a drawer. */
  embedded?: boolean;
  focusSection?: BusinessRuleSectionId | null;
  onUpdateTableConfig: (patch: Partial<TableConfig>) => void;
  onAddInvariant?: (inv: BusinessInvariantConfig) => void;
  onJumpToTable?: (tableKey: string) => void;
}

export function BusinessRulesPanel({
  workspace,
  projectConfig,
  table,
  allTables,
  tableConfig,
  canEdit,
  embedded = false,
  focusSection,
  onUpdateTableConfig,
  onAddInvariant,
  onJumpToTable,
}: BusinessRulesPanelProps) {
  const tableKey = formatTableId(table.id);
  const tableLabel = formatSqlTableName(table.id);
  const columnOptions = table.columns.map((c) => c.name);
  const nullableColumnOptions = table.columns.filter((c) => c.nullable).map((c) => c.name);
  const dateColumnOptions = table.columns
    .filter((c) => c.logicalType === 'DATE' || c.logicalType === 'TIMESTAMP')
    .map((c) => c.name);
  const numericColumnOptions = table.columns
    .filter((c) => ['INTEGER', 'BIGINT', 'DECIMAL', 'DOUBLE'].includes(c.logicalType))
    .map((c) => c.name);

  const externalParentFks = table.foreignKeys.filter((fk) => formatTableId(fk.targetTable) !== tableKey);
  const hasParentFks = externalParentFks.length > 0;
  const parentTableOptions = Array.from(new Set(externalParentFks.map((fk) => formatTableId(fk.targetTable))));
  const hasSelfRefFk = table.foreignKeys.some((fk) => formatTableId(fk.targetTable) === tableKey);

  const drivingParentKey =
    tableConfig.lifecycleChain?.parentTable ||
    tableConfig.stateMachine?.parentTable ||
    tableConfig.parentTable ||
    parentTableOptions[0] ||
    null;

  const parentSources = useMemo(
    () => buildParentColumnSources(externalParentFks, allTables, drivingParentKey),
    [externalParentFks, allTables, drivingParentKey]
  );

  const drivingParentDef = useMemo(
    () =>
      drivingParentKey
        ? (allTables.find(
            (t) =>
              formatTableId(t.id) === drivingParentKey ||
              formatSqlTableName(t.id) === drivingParentKey ||
              t.id.name === drivingParentKey
          ) ?? null)
        : null,
    [allTables, drivingParentKey]
  );
  const parentColumnOptions = drivingParentDef?.columns.map((c) => c.name) ?? [];
  const parentDateColumnOptions = (drivingParentDef?.columns ?? [])
    .filter((c) => c.logicalType === 'DATE' || c.logicalType === 'TIMESTAMP')
    .map((c) => c.name);
  const parentNumericColumnOptions = (drivingParentDef?.columns ?? [])
    .filter((c) => ['INTEGER', 'BIGINT', 'DECIMAL', 'DOUBLE'].includes(c.logicalType))
    .map((c) => c.name);

  const referencingChildTables = useMemo(
    () =>
      allTables.filter(
        (t) =>
          formatTableId(t.id) !== tableKey && t.foreignKeys.some((fk) => formatTableId(fk.targetTable) === tableKey)
      ),
    [allTables, tableKey]
  );

  const sectionCounts = useMemo(() => countRulesBySection(tableConfig), [tableConfig]);
  const eligibleSections = useMemo(
    () =>
      computeEligibleTableRuleSections({
        hasParentFks,
        externalParentFkCount: externalParentFks.length,
        hasSelfRefFk,
        totalColumns: table.columns.length,
        numericColumnCount: numericColumnOptions.length,
        dateColumnCount: dateColumnOptions.length,
        nullableColumnCount: nullableColumnOptions.length,
        counts: sectionCounts,
      }),
    [
      hasParentFks,
      externalParentFks.length,
      hasSelfRefFk,
      table.columns.length,
      numericColumnOptions.length,
      dateColumnOptions.length,
      nullableColumnOptions.length,
      sectionCounts,
    ]
  );

  const defaultSection = eligibleSections[0]?.id ?? 'unique';
  const [drawerOpen, setDrawerOpen] = useState(false);
  const [selectedSection, setSelectedSection] = useState<BusinessRuleSectionId>(focusSection ?? defaultSection);

  useEffect(() => {
    if (focusSection) {
      setSelectedSection(focusSection);
      if (!embedded) {
        setDrawerOpen(true);
      }
    }
  }, [focusSection, embedded]);

  const [autoVerify, setAutoVerify] = useState(true);
  const [rulePreview, setRulePreview] = useState<PreviewResponse | null>(null);
  const [rulePreviewLoading, setRulePreviewLoading] = useState(false);
  const [rulePreviewError, setRulePreviewError] = useState<string | null>(null);

  async function runRulePreview() {
    if (!workspace) return;
    setRulePreviewLoading(true);
    setRulePreviewError(null);
    try {
      const res = await api.previewTable(workspace, tableKey, 8, projectConfig);
      setRulePreview(res);
    } catch (e) {
      setRulePreviewError(String(e));
    } finally {
      setRulePreviewLoading(false);
    }
  }

  const showUndoDeleteNotification = useCallback(
    (label: string, restorePatch: Partial<TableConfig>) => {
      const id = `undo-rule-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`;
      notifications.show({
        id,
        color: 'gray',
        autoClose: 6000,
        title: 'Rule removed',
        message: (
          <Group justify="space-between" gap="xs" wrap="nowrap">
            <Text size="xs">{label}</Text>
            <Button
              size="compact-xs"
              variant="light"
              color="indigo"
              leftSection={<RotateCcw size={11} />}
              onClick={() => {
                onUpdateTableConfig(restorePatch);
                notifications.hide(id);
              }}
            >
              Undo
            </Button>
          </Group>
        ),
      });
    },
    [onUpdateTableConfig]
  );

  // Reuse single-source-of-truth rule summaries from Rules & Gates (real Quality Gate verification + plain-English details)
  const activeRuleRows = useMemo(() => {
    const baseConfig: ProjectConfig = projectConfig ?? {
      name: workspace ?? 'project',
      dialect: 'POSTGRESQL',
      locale: 'en-US',
      seed: 42,
      defaultRows: 100,
      edgeCaseRate: 0,
      chunkCommitSize: 1000,
      ddlFiles: [],
      tables: {},
      invariants: [],
    };
    const cfgKey = resolveTableConfigKey(baseConfig, tableKey, tableLabel, table.id.name);
    const effectiveConfig: ProjectConfig = {
      ...baseConfig,
      tables: { ...(baseConfig.tables ?? {}), [cfgKey]: tableConfig },
    };
    return buildRuleSummaries({
      tables: [table],
      config: effectiveConfig,
      onConfigChange: () => undefined,
      onDeleteWithUndo: (desc, nextConfig) => {
        const nextTc = nextConfig.tables?.[cfgKey] ?? {};
        const prevSnapshot = { ...tableConfig };
        onUpdateTableConfig({
          parentCardinalityRules: nextTc.parentCardinalityRules,
          lifecycleChain: nextTc.lifecycleChain,
          stateMachine: nextTc.stateMachine,
          siblingSplits: nextTc.siblingSplits,
          scopedForeignKeys: nextTc.scopedForeignKeys,
          nonOverlappingRanges: nextTc.nonOverlappingRanges,
          exclusiveGroups: nextTc.exclusiveGroups,
          logicalUniqueKeys: nextTc.logicalUniqueKeys,
          rowInvariants: nextTc.rowInvariants,
          linkedColumns: nextTc.linkedColumns,
          nullGroups: nextTc.nullGroups,
          timeSeriesDrifts: nextTc.timeSeriesDrifts,
          categoricalDependencies: nextTc.categoricalDependencies,
          selfRefHierarchy: nextTc.selfRefHierarchy,
          stateAccumulators: nextTc.stateAccumulators,
          dagEdges: nextTc.dagEdges,
          polymorphicForeignKeys: nextTc.polymorphicForeignKeys,
        });
        showUndoDeleteNotification(desc, prevSnapshot);
      },
    });
  }, [
    projectConfig,
    workspace,
    table,
    tableKey,
    tableLabel,
    tableConfig,
    onUpdateTableConfig,
    showUndoDeleteNotification,
  ]);

  const anchorDropdownData = buildAnchorDropdownData(parentDateColumnOptions, drivingParentDef?.id.name);

  function openRuleDrawer(section?: BusinessRuleSectionId) {
    setSelectedSection(section ?? defaultSection);
    setDrawerOpen(true);
  }

  const sharedEditorProps = {
    workspace,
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
    drivingParentName: drivingParentDef?.id.name,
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
    onSelectSection: setSelectedSection,
    activeRuleRows,
    preferOverview: Boolean(embedded && focusSection == null),
    autoVerify,
    onAutoVerifyChange: setAutoVerify,
    onUpdateTableConfig,
    onAddInvariant,
    onShowUndoDelete: showUndoDeleteNotification,
    rulePreview,
    rulePreviewLoading,
    rulePreviewError,
    onRunRulePreview: () => void runRulePreview(),
    onClearRulePreview: () => {
      setRulePreview(null);
      setRulePreviewError(null);
    },
  };

  // Context bar (shared in both Table Studio ledger mode & embedded Edit Drawer mode)
  const parentContextBar = !hasParentFks ? (
    <Group gap="xs" wrap="wrap" style={{ flex: 1, minWidth: 200 }}>
      <Text size="xs" c="dimmed">
        <strong>{table.id.name}</strong> is a root table — parent-child rules live on child tables
        {referencingChildTables.length > 0 ? ':' : '.'}
      </Text>
      {referencingChildTables.length > 0 &&
        onJumpToTable &&
        referencingChildTables.map((ct) => (
          <Button
            key={formatTableId(ct.id)}
            size="compact-xs"
            variant="default"
            rightSection={<ArrowRight size={11} aria-hidden="true" />}
            onClick={() => onJumpToTable(formatTableId(ct.id))}
          >
            {ct.id.name}
          </Button>
        ))}
    </Group>
  ) : parentSources.length > 1 ? (
    <Group gap="xs" wrap="wrap" style={{ flex: 1, minWidth: 200 }}>
      <Badge size="xs" color="indigo" variant="light">
        Multi-Parent Table ({parentSources.length} parents)
      </Badge>
      <Text size="xs" c="dimmed">
        Primary driver:
      </Text>
      <Select
        size="xs"
        w={200}
        aria-label="Primary driver parent table"
        disabled={!canEdit}
        data={parentTableOptions}
        value={drivingParentKey}
        onChange={(v) => onUpdateTableConfig({ parentTable: v || undefined })}
      />
    </Group>
  ) : (
    <Text size="xs" c="dimmed" style={{ flex: 1, minWidth: 200 }}>
      Linked parent table:{' '}
      <Code>{drivingParentDef ? formatSqlTableName(drivingParentDef.id) : parentTableOptions[0]}</Code>
    </Text>
  );

  // Embedded mode: used inside Rules & Gates's Edit Drawer (renders full-height 2-pane editor directly, no nested drawer)
  if (embedded) {
    return (
      <Stack gap="sm" style={{ flex: 1, minHeight: 0 }}>
        <Group justify="space-between" wrap="wrap" gap="xs">
          {parentContextBar}
          <Group gap="xs" wrap="wrap">
            {workspace && (
              <Button
                size="compact-xs"
                variant="light"
                color="indigo"
                leftSection={<Eye size={12} aria-hidden="true" />}
                loading={rulePreviewLoading}
                onClick={() => void runRulePreview()}
              >
                Test &amp; Preview Rows
              </Button>
            )}
            {canEdit && onAddInvariant && (
              <Switch
                size="xs"
                checked={autoVerify}
                onChange={(e) => setAutoVerify(e.currentTarget.checked)}
                label="Auto-verify new rules in Quality Report"
              />
            )}
          </Group>
        </Group>
        <TableRuleTwoPaneBody {...sharedEditorProps} />
      </Stack>
    );
  }

  // Default Table Studio mode: Frameless Active Rules Ledger + Full-Height 2-Pane Drawer
  return (
    <Stack gap="sm">
      <Group justify="space-between" align="center" wrap="wrap" gap="xs">
        {parentContextBar}
        {activeRuleRows.length > 0 && canEdit && (
          <Button
            size="xs"
            color="indigo"
            leftSection={<Plus size={13} aria-hidden="true" />}
            onClick={() => openRuleDrawer()}
          >
            Add Rule
          </Button>
        )}
      </Group>

      <StudioLedgerTable
        ariaLabel={`Active business rules for ${table.id.name}`}
        isEmpty={activeRuleRows.length === 0}
        emptyContent={
          <Stack align="center" gap="xs" py="lg" px="md">
            <ShieldCheck size={20} color="var(--mantine-color-indigo-5)" aria-hidden="true" />
            <Text size="sm" fw={600}>
              No business rules configured on {table.id.name} yet
            </Text>
            <Text size="xs" c="dimmed" ta="center" maw={520}>
              {hasParentFks
                ? 'Add parent-child counts, lifecycles, exact 100% splits, uniqueness, or row-level invariants for this table.'
                : 'Add table-level invariants such as No Duplicate Values, Either/Or exclusivity, Row Checks, Conditional Categories, or Tree Depth limits.'}
            </Text>
            <Group gap="xs" mt={4} wrap="wrap" justify="center">
              {canEdit && (
                <Button
                  size="xs"
                  color="indigo"
                  leftSection={<Plus size={13} aria-hidden="true" />}
                  onClick={() => openRuleDrawer()}
                >
                  Add Rule for {table.id.name}
                </Button>
              )}
              {!hasParentFks && referencingChildTables.length > 0 && onJumpToTable && (
                <Button
                  size="xs"
                  variant="default"
                  rightSection={<ArrowRight size={12} aria-hidden="true" />}
                  onClick={() => onJumpToTable(formatTableId(referencingChildTables[0].id))}
                >
                  Configure parent-child rules on {referencingChildTables[0].id.name}
                </Button>
              )}
            </Group>
          </Stack>
        }
      >
        <Table striped highlightOnHover verticalSpacing="xs" fz="xs">
          <Table.Thead>
            <Table.Tr>
              <Table.Th scope="col" w={190}>
                Rule Pattern
              </Table.Th>
              <Table.Th scope="col">Configuration Summary</Table.Th>
              <Table.Th scope="col" w={120}>
                Quality Gate
              </Table.Th>
              <Table.Th scope="col" ta="right" w={140}>
                Actions
              </Table.Th>
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {activeRuleRows.map((row) => (
              <Table.Tr key={row.id}>
                <Table.Td>
                  <Badge size="xs" variant="light" color={row.badgeColor}>
                    {row.category}
                  </Badge>
                </Table.Td>
                <Table.Td>
                  <Text size="xs" fw={600} lh={1.3}>
                    {row.summary}
                  </Text>
                  <Text size="11px" c="dimmed" ff="monospace" lh={1.3}>
                    {row.detail}
                  </Text>
                </Table.Td>
                <Table.Td>
                  {row.verified ? (
                    <Badge
                      size="xs"
                      color="teal"
                      variant="light"
                      leftSection={<CheckCircle2 size={10} aria-hidden="true" />}
                    >
                      Verified
                    </Badge>
                  ) : (
                    <Badge size="xs" color="gray" variant="light">
                      Not gated
                    </Badge>
                  )}
                </Table.Td>
                <Table.Td ta="right">
                  <Group gap={4} justify="flex-end" wrap="nowrap">
                    <Button
                      size="compact-xs"
                      variant="subtle"
                      color="indigo"
                      leftSection={
                        canEdit ? <Pencil size={11} aria-hidden="true" /> : <Eye size={11} aria-hidden="true" />
                      }
                      onClick={() => openRuleDrawer(row.sectionId)}
                    >
                      {canEdit ? 'Edit' : 'View'}
                    </Button>
                    {canEdit && (
                      <Button
                        size="compact-xs"
                        variant="subtle"
                        color="red"
                        aria-label={`Remove ${row.summary}`}
                        leftSection={<Trash2 size={11} aria-hidden="true" />}
                        onClick={row.onDelete}
                      >
                        Remove
                      </Button>
                    )}
                  </Group>
                </Table.Td>
              </Table.Tr>
            ))}
          </Table.Tbody>
        </Table>
      </StudioLedgerTable>

      <TableRuleEditorDrawer opened={drawerOpen} onClose={() => setDrawerOpen(false)} {...sharedEditorProps} />
    </Stack>
  );
}
