import { useEffect, useMemo, useState } from 'react';
import {
  Accordion,
  ActionIcon,
  Alert,
  Badge,
  Button,
  Card,
  Code,
  Group,
  ScrollArea,
  Select,
  Stack,
  Switch,
  Table,
  Text,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import {
  ArrowRight,
  Eye,
  EyeOff,
  Link2,
  ListTree,
  RefreshCw,
  RotateCcw,
  ShieldCheck,
  TrendingUp,
  X,
} from 'lucide-react';
import { api } from '../api';
import { withStableKeys } from '../utils/listKeys';
import {
  formatSqlTableName,
  formatTableId,
  type BusinessInvariantConfig,
  type PreviewResponse,
  type ProjectConfig,
  type TableConfig,
  type TableDef,
} from '../types';
import { CategoricalDependenciesEditor, NullGroupsEditor, TimeSeriesDriftsEditor } from './AdvancedStatsRulesEditors';
import { LinkedColumnsEditor } from './LinkedColumnsEditor';
import type { ParentColumnSource } from './VisualConditionBuilder';
import {
  CardinalityRuleAccordion,
  RowConstraintsAccordions,
  SelfRefHierarchyAccordion,
} from './rules/ConstraintsAndHierarchyAccordions';
import { LifecycleRuleAccordion } from './rules/LifecycleRuleAccordion';
import { SplitsAndIntervalsAccordions } from './rules/SplitsAndIntervalsAccordions';
import { StateMachineRuleAccordion } from './rules/StateMachineRuleAccordion';
import { buildAnchorDropdownData, RuleAccordionHeader } from './rules/ruleAccordionShared';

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
  | 'hierarchy';

interface BusinessRulesPanelProps {
  workspace?: string;
  projectConfig?: ProjectConfig;
  table: TableDef;
  allTables: TableDef[];
  tableConfig: TableConfig;
  canEdit: boolean;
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
  focusSection,
  onUpdateTableConfig,
  onAddInvariant,
  onJumpToTable,
}: BusinessRulesPanelProps) {
  const tableKey = formatTableId(table.id);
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

  // Resolve primary driving parent table & ALL linked parent tables (multi-parent / junction table support!)
  const drivingParentKey =
    tableConfig.lifecycleChain?.parentTable ||
    tableConfig.stateMachine?.parentTable ||
    tableConfig.parentTable ||
    parentTableOptions[0] ||
    null;

  const parentSources = useMemo<ParentColumnSource[]>(() => {
    const out: ParentColumnSource[] = [];
    const seen = new Set<string>();
    for (const fk of externalParentFks) {
      const targetFq = formatTableId(fk.targetTable);
      const fkCol = fk.sourceColumns[0] ?? fk.targetTable.name;
      const dedupeKey = `${fkCol}::${targetFq}`;
      if (seen.has(dedupeKey)) continue;
      seen.add(dedupeKey);
      const parentDef = allTables.find(
        (t) => formatTableId(t.id) === targetFq || formatSqlTableName(t.id) === targetFq
      );
      if (!parentDef) continue;
      const isDriving =
        drivingParentKey != null &&
        (targetFq === drivingParentKey ||
          formatSqlTableName(parentDef.id) === drivingParentKey ||
          parentDef.id.name === drivingParentKey);
      out.push({
        fkColumn: fkCol,
        parentName: parentDef.id.name,
        isDriving,
        columns: parentDef.columns.map((c) => c.name),
      });
    }
    // Sort driving parent first
    out.sort((a, b) => Number(b.isDriving) - Number(a.isDriving));
    return out;
  }, [externalParentFks, allTables, drivingParentKey]);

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

  // Child tables referencing this table (for helpful jump links on root tables)
  const referencingChildTables = useMemo(
    () =>
      allTables.filter(
        (t) =>
          formatTableId(t.id) !== tableKey && t.foreignKeys.some((fk) => formatTableId(fk.targetTable) === tableKey)
      ),
    [allTables, tableKey]
  );

  // Rule lists
  const pcrRules = tableConfig.parentCardinalityRules ?? [];
  const lifecycle = tableConfig.lifecycleChain;
  const stateMachine = tableConfig.stateMachine;
  const siblingSplits = tableConfig.siblingSplits ?? [];
  const scopedFks = tableConfig.scopedForeignKeys ?? [];
  const nonOverlappingRanges = tableConfig.nonOverlappingRanges ?? [];
  const exclusiveGroups = tableConfig.exclusiveGroups ?? [];
  const logicalUniques = tableConfig.logicalUniqueKeys ?? [];
  const rowInvariants = tableConfig.rowInvariants ?? [];
  const linkedColumns = tableConfig.linkedColumns ?? [];
  const nullGroups = tableConfig.nullGroups ?? [];
  const timeSeriesDrifts = tableConfig.timeSeriesDrifts ?? [];
  const categoricalDependencies = tableConfig.categoricalDependencies ?? [];
  const selfRef = tableConfig.selfRefHierarchy;

  // Controlled accordion state so clicking "Edit on Table" from overview focuses the exact rule section!
  const [openPanels, setOpenPanels] = useState<string[]>(() => {
    if (focusSection) return [focusSection];
    const open: string[] = [];
    if (pcrRules.length > 0) open.push('cardinality');
    if ((lifecycle?.steps?.length ?? 0) > 0) open.push('lifecycle');
    if ((stateMachine?.states?.length ?? 0) > 0) open.push('state-machine');
    if (siblingSplits.length > 0) open.push('splits');
    if (scopedFks.length > 0) open.push('scoped-fk');
    if (nonOverlappingRanges.length > 0) open.push('intervals');
    if (exclusiveGroups.length > 0) open.push('xor');
    if (logicalUniques.length > 0) open.push('unique');
    if (rowInvariants.length > 0) open.push('row-rules');
    if (linkedColumns.length > 0) open.push('linked-columns');
    if (nullGroups.length > 0) open.push('null-groups');
    if (timeSeriesDrifts.length > 0) open.push('time-series');
    if (categoricalDependencies.length > 0) open.push('cat-deps');
    if (selfRef != null) open.push('hierarchy');
    if (open.length === 0) open.push(hasParentFks ? 'cardinality' : 'unique');
    return open;
  });

  useEffect(() => {
    if (focusSection) {
      setOpenPanels((prev) => (prev.includes(focusSection) ? prev : [...prev, focusSection]));
    }
  }, [focusSection]);

  // Shared toggle & live rule preview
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

  function showUndoDeleteNotification(label: string, restorePatch: Partial<TableConfig>) {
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
  }

  // Friendly Start Anchor Date dropdown options shared across Lifecycle, State Machine, and Interval rules
  const anchorDropdownData = buildAnchorDropdownData(parentDateColumnOptions, drivingParentDef?.id.name);

  return (
    <Stack gap="sm">
      {!hasParentFks ? (
        <Alert variant="light" color="indigo" icon={<ShieldCheck size={16} />}>
          <Stack gap={6}>
            <Group justify="space-between" wrap="wrap" gap="xs">
              <Text size="xs" style={{ flex: 1 }}>
                <strong>{table.id.name}</strong> is a <strong>parent / root table</strong> (no outgoing parent foreign
                keys). Parent-child rules like Conditional Child Counts, Lifecycles, and 100% Splits are configured on
                its <strong>child tables</strong>:
              </Text>
              {workspace && (
                <Button
                  size="compact-xs"
                  variant="white"
                  color="indigo"
                  leftSection={<Eye size={12} />}
                  loading={rulePreviewLoading}
                  onClick={runRulePreview}
                >
                  Preview Sample Rows
                </Button>
              )}
            </Group>
            {referencingChildTables.length > 0 && onJumpToTable && (
              <Group gap={6} wrap="wrap">
                {referencingChildTables.map((ct) => (
                  <Button
                    key={formatTableId(ct.id)}
                    size="compact-xs"
                    variant="white"
                    color="indigo"
                    rightSection={<ArrowRight size={11} />}
                    onClick={() => onJumpToTable(formatTableId(ct.id))}
                  >
                    {ct.id.name}
                  </Button>
                ))}
              </Group>
            )}
          </Stack>
        </Alert>
      ) : (
        <Group justify="space-between" wrap="wrap" gap="xs">
          <Group gap="xs" wrap="wrap">
            {parentSources.length > 1 ? (
              <>
                <Badge size="xs" color="indigo" variant="light">
                  Multi-Parent Table ({parentSources.length} parents)
                </Badge>
                <Text size="xs" c="dimmed">
                  Primary driver:
                </Text>
                <Select
                  size="xs"
                  w={200}
                  disabled={!canEdit}
                  data={parentTableOptions}
                  value={drivingParentKey}
                  onChange={(v) => onUpdateTableConfig({ parentTable: v || undefined })}
                />
                <Text size="xs" c="dimmed">
                  · Condition dropdowns include columns from all {parentSources.length} parent tables!
                </Text>
              </>
            ) : (
              <Text size="xs" c="dimmed">
                Linked parent table:{' '}
                <Code>{drivingParentDef ? formatSqlTableName(drivingParentDef.id) : parentTableOptions[0]}</Code>
              </Text>
            )}
          </Group>
          <Group gap="xs" wrap="wrap">
            {workspace && (
              <Button
                size="compact-xs"
                variant="light"
                color="indigo"
                leftSection={<Eye size={12} />}
                loading={rulePreviewLoading}
                onClick={runRulePreview}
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
      )}

      {/* Inline Live Rule Preview (runs against current unsaved draft config!) */}
      {rulePreviewError && (
        <Alert color="red" variant="light" withCloseButton onClose={() => setRulePreviewError(null)} py={8}>
          <Text size="xs">{rulePreviewError}</Text>
        </Alert>
      )}
      {rulePreview && (
        <Card withBorder p="xs" radius="sm" bg="var(--mantine-color-body)">
          <Stack gap={6}>
            <Group justify="space-between" wrap="wrap" gap="xs">
              <Group gap="xs">
                <Badge size="xs" color="teal" variant="light">
                  Live Rule Preview ({rulePreview.rows.length} rows)
                </Badge>
                <Text size="xs" c="dimmed">
                  Generated live from your current draft rules for <Code>{table.id.name}</Code>
                </Text>
              </Group>
              <Group gap={4}>
                <Button
                  size="compact-xs"
                  variant="subtle"
                  leftSection={<RefreshCw size={11} />}
                  loading={rulePreviewLoading}
                  onClick={runRulePreview}
                >
                  Refresh
                </Button>
                <ActionIcon
                  size="xs"
                  variant="subtle"
                  color="gray"
                  onClick={() => setRulePreview(null)}
                  aria-label="Close preview"
                >
                  <X size={12} />
                </ActionIcon>
              </Group>
            </Group>
            {rulePreview.rows.length === 0 ? (
              <Text size="xs" c="dimmed" fs="italic">
                0 rows generated in this sample (for example, if all sampled parents matched a 0-row rule).
              </Text>
            ) : (
              <ScrollArea mah={220}>
                <Table striped withTableBorder fz="11px" verticalSpacing={4}>
                  <Table.Thead>
                    <Table.Tr>
                      {rulePreview.columns.map((c) => (
                        <Table.Th key={c} ff="monospace">
                          {c}
                        </Table.Th>
                      ))}
                    </Table.Tr>
                  </Table.Thead>
                  <Table.Tbody>
                    {withStableKeys(rulePreview.rows, (row) =>
                      rulePreview.columns.map((c) => String(row[c] ?? '')).join('\x1f')
                    ).map(({ item: row, key }) => (
                      <Table.Tr key={key}>
                        {rulePreview.columns.map((c) => (
                          <Table.Td key={c} ff="monospace">
                            {row[c] == null ? (
                              <Text span c="dimmed" fs="italic">
                                NULL
                              </Text>
                            ) : (
                              String(row[c])
                            )}
                          </Table.Td>
                        ))}
                      </Table.Tr>
                    ))}
                  </Table.Tbody>
                </Table>
              </ScrollArea>
            )}
          </Stack>
        </Card>
      )}

      <Accordion variant="separated" multiple value={openPanels} onChange={setOpenPanels}>
        {hasParentFks && (
          <>
            {/* 1. Conditional Child Counts */}
            <CardinalityRuleAccordion
              tableName={table.id.name}
              tableKey={tableKey}
              pcrRules={pcrRules}
              existingParentTable={tableConfig.parentTable}
              drivingParentKey={drivingParentKey}
              columnOptions={columnOptions}
              parentColumnOptions={parentColumnOptions}
              parentSources={parentSources}
              canEdit={canEdit}
              autoVerify={autoVerify}
              onUpdateTableConfig={onUpdateTableConfig}
              onAddInvariant={onAddInvariant}
              onShowUndoDelete={showUndoDeleteNotification}
            />

            {/* 2. Ordered Lifecycle / Event Steps */}
            <LifecycleRuleAccordion
              lifecycle={lifecycle}
              canEdit={canEdit}
              parentTableOptions={parentTableOptions}
              drivingParentKey={drivingParentKey}
              columnOptions={columnOptions}
              dateColumnOptions={dateColumnOptions}
              parentColumnOptions={parentColumnOptions}
              parentSources={parentSources}
              anchorDropdownData={anchorDropdownData}
              onUpdateTableConfig={onUpdateTableConfig}
              onShowUndoDelete={showUndoDeleteNotification}
            />

            {/* 2b. Branching State Machine (Weighted Markov Lifecycle) */}
            <StateMachineRuleAccordion
              tableName={table.id.name}
              tableKey={tableKey}
              stateMachine={stateMachine}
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
              onShowUndoDelete={showUndoDeleteNotification}
            />
          </>
        )}

        {/* 3. Exact Total Splits, 3b. Same-Owner FKs, 3c. Non-Overlapping Date Intervals */}
        <SplitsAndIntervalsAccordions
          tableKey={tableKey}
          allTables={allTables}
          hasParentFks={hasParentFks}
          externalParentFks={externalParentFks}
          drivingParentKey={drivingParentKey}
          drivingParentName={drivingParentDef?.id.name}
          columnOptions={columnOptions}
          numericColumnOptions={numericColumnOptions}
          dateColumnOptions={dateColumnOptions}
          parentNumericColumnOptions={parentNumericColumnOptions}
          anchorDropdownData={anchorDropdownData}
          siblingSplits={siblingSplits}
          scopedFks={scopedFks}
          nonOverlappingRanges={nonOverlappingRanges}
          canEdit={canEdit}
          autoVerify={autoVerify}
          onUpdateTableConfig={onUpdateTableConfig}
          onAddInvariant={onAddInvariant}
          onShowUndoDelete={showUndoDeleteNotification}
        />

        {/* 4. Either / Or (XOR), 5. Conditional Unique Keys, 6. Row-Level Validation Rules */}
        <RowConstraintsAccordions
          tableKey={tableKey}
          columnOptions={columnOptions}
          nullableColumnOptions={nullableColumnOptions}
          exclusiveGroups={exclusiveGroups}
          logicalUniques={logicalUniques}
          rowInvariants={rowInvariants}
          canEdit={canEdit}
          autoVerify={autoVerify}
          onUpdateTableConfig={onUpdateTableConfig}
          onAddInvariant={onAddInvariant}
          onShowUndoDelete={showUndoDeleteNotification}
        />

        {/* 6b. Linked Columns (Same-Table & Cross-Table Conditional Gaussian Copula) */}
        {(numericColumnOptions.length + dateColumnOptions.length >= 2 ||
          (hasParentFks && numericColumnOptions.length + dateColumnOptions.length >= 1) ||
          linkedColumns.length > 0) && (
          <Accordion.Item value="linked-columns">
            <RuleAccordionHeader
              icon={<Link2 size={16} />}
              ruleId="linked-columns"
              badge={
                linkedColumns.length > 0 ? (
                  <Badge size="xs" color="indigo">
                    {linkedColumns.length}
                  </Badge>
                ) : undefined
              }
            />
            <Accordion.Panel>
              <LinkedColumnsEditor
                table={table}
                allTables={allTables}
                projectConfig={projectConfig}
                tableConfig={tableConfig}
                canEdit={canEdit}
                onUpdate={(next) => onUpdateTableConfig({ linkedColumns: next })}
              />
            </Accordion.Panel>
          </Accordion.Item>
        )}

        {/* 6c. Correlated Nullability ("Blank Together") */}
        {(nullableColumnOptions.length >= 2 || nullGroups.length > 0) && (
          <Accordion.Item value="null-groups">
            <RuleAccordionHeader
              icon={<EyeOff size={16} />}
              ruleId="null-groups"
              badge={
                nullGroups.length > 0 ? (
                  <Badge size="xs" color="gray">
                    {nullGroups.length}
                  </Badge>
                ) : undefined
              }
            />
            <Accordion.Panel>
              <NullGroupsEditor
                table={table}
                tableConfig={tableConfig}
                canEdit={canEdit}
                onUpdate={(next) => onUpdateTableConfig({ nullGroups: next })}
              />
            </Accordion.Panel>
          </Accordion.Item>
        )}

        {/* 6d. Sequential Time-Series Drift (AR(1) / Random Walk) */}
        {(numericColumnOptions.length >= 1 || timeSeriesDrifts.length > 0) && (
          <Accordion.Item value="time-series">
            <RuleAccordionHeader
              icon={<TrendingUp size={16} />}
              ruleId="time-series"
              badge={
                timeSeriesDrifts.length > 0 ? (
                  <Badge size="xs" color="gray">
                    {timeSeriesDrifts.length}
                  </Badge>
                ) : undefined
              }
            />
            <Accordion.Panel>
              <TimeSeriesDriftsEditor
                table={table}
                allTables={allTables}
                tableConfig={tableConfig}
                canEdit={canEdit}
                onUpdate={(next) => onUpdateTableConfig({ timeSeriesDrifts: next })}
              />
            </Accordion.Panel>
          </Accordion.Item>
        )}

        {/* 6e. Joint Categorical Dependencies (CPT) */}
        {(table.columns.length >= 2 || categoricalDependencies.length > 0) && (
          <Accordion.Item value="cat-deps">
            <RuleAccordionHeader
              icon={<ListTree size={16} />}
              ruleId="cat-deps"
              badge={
                categoricalDependencies.length > 0 ? (
                  <Badge size="xs" color="gray">
                    {categoricalDependencies.length}
                  </Badge>
                ) : undefined
              }
            />
            <Accordion.Panel>
              <CategoricalDependenciesEditor
                table={table}
                allTables={allTables}
                tableConfig={tableConfig}
                canEdit={canEdit}
                onUpdate={(next) => onUpdateTableConfig({ categoricalDependencies: next })}
              />
            </Accordion.Panel>
          </Accordion.Item>
        )}

        {/* 7. Self-Referencing Hierarchy Depth Limit */}
        {hasSelfRefFk && (
          <SelfRefHierarchyAccordion
            selfRef={selfRef}
            canEdit={canEdit}
            onUpdateTableConfig={onUpdateTableConfig}
            onShowUndoDelete={showUndoDeleteNotification}
          />
        )}
      </Accordion>
    </Stack>
  );
}
