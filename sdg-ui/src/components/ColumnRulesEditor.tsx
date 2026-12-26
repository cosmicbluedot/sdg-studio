import {
  Alert,
  Badge,
  Button,
  Group,
  Kbd,
  Paper,
  SegmentedControl,
  Stack,
  Table,
  Tabs,
  Text,
  TextInput,
  Tooltip,
} from '@mantine/core';
import { useMediaQuery } from '@mantine/hooks';
import { notifications } from '@mantine/notifications';
import { KeyRound, Link2, Lock, Search, ShieldCheck, SlidersHorizontal, Table2 } from 'lucide-react';
import { useEffect, useMemo, useRef, useState } from 'react';
import { api } from '../api';
import {
  type ColumnRuleConfig,
  formatTableId,
  type PreviewResponse,
  type ProjectConfig,
  type TableConfig,
  type TableDef,
  type ValidationIssue,
  type ValidationQuickFix,
} from '../types';
import { formatSqlType } from '../utils/sqlTypeFormat';
import { type BusinessRuleSectionId, BusinessRulesPanel } from './BusinessRulesPanel';
import { ColumnInspectorPanel } from './tables/ColumnInspectorPanel';
import { summarizeColumnRule } from './tables/columnRuleSummary';
import * as tableHelpers from './tables/datePreview';
import { SamplePreviewCard } from './tables/SamplePreviewCard';
import { TableAdvancedTabPanels, TableAdvancedTabTriggers } from './tables/TableAdvancedTabs';
import { TableStudioHeaderBand } from './tables/TableStudioHeaderBand';

interface ColumnRulesEditorProps {
  workspace: string;
  table: TableDef;
  allTables: TableDef[];
  config: ProjectConfig;
  isDirty: boolean;
  canEdit?: boolean;
  hideInlineSaveActions?: boolean;
  onConfigChange: (updated: ProjectConfig) => void;
  onSaveConfig: (updated: ProjectConfig) => Promise<void>;
  onRevertConfig: () => void;
  focusRuleSection?: BusinessRuleSectionId | null;
  focusColumn?: string | null;
  onJumpToTable?: (tableKey: string, focusSection?: BusinessRuleSectionId) => void;
  validationIssues?: ValidationIssue[];
  onApplyFix?: (fix: ValidationQuickFix) => Promise<void>;
}

export function ColumnRulesEditor({
  workspace,
  table,
  allTables,
  config,
  isDirty,
  canEdit = true,
  hideInlineSaveActions = false,
  onConfigChange,
  onSaveConfig,
  onRevertConfig,
  focusRuleSection,
  focusColumn,
  onJumpToTable,
  validationIssues = [],
  onApplyFix,
}: ColumnRulesEditorProps) {
  const isWideStudio = useMediaQuery('(min-width: 1360px)', true, { getInitialValueInEffect: false });
  const tableKey = formatTableId(table.id);
  const tableCfg = tableHelpers.resolveTableConfig(config, table, tableKey);
  const [colSearch, setColSearch] = useState('');
  const [colFilter, setColFilter] = useState<tableHelpers.ColFilter>('all');
  const [editingColName, setEditingColName] = useState<string | null>(() => focusColumn ?? null);
  const [focusedColName, setFocusedColName] = useState<string | null>(() => focusColumn ?? null);
  const [preview, setPreview] = useState<PreviewResponse | null>(null);
  const [previewLoading, setPreviewLoading] = useState(false);
  const [saving, setSaving] = useState(false);
  const previewReqRef = useRef(0);
  const [advancedTab, setAdvancedTab] = useState<string>(() => (focusRuleSection ? 'invariants' : 'columns'));

  useEffect(() => {
    if (focusRuleSection) setAdvancedTab('invariants');
  }, [focusRuleSection]);

  const prevTableKeyRef = useRef(tableKey);
  const focusColumnRef = useRef(focusColumn);
  focusColumnRef.current = focusColumn;

  useEffect(() => {
    if (!focusColumn) return;
    setAdvancedTab('columns');
    setEditingColName(focusColumn);
    setFocusedColName(focusColumn);
  }, [focusColumn]);

  useEffect(() => {
    if (prevTableKeyRef.current !== tableKey) {
      prevTableKeyRef.current = tableKey;
    }
    setPreview(null);
    if (!focusColumnRef.current) {
      setEditingColName(null);
      setFocusedColName(null);
    }
  }, [tableKey]);

  const { badges: activeRuleBadges, totalCount: totalBusinessRules } =
    tableHelpers.summarizeActiveBusinessRules(tableCfg);
  const pkColSet = useMemo(
    () => new Set(table.primaryKeyColumns.map((c) => c.toUpperCase())),
    [table.primaryKeyColumns]
  );
  const fkColSet = useMemo(
    () => new Set(table.foreignKeys.flatMap((fk) => fk.sourceColumns.map((c) => c.toUpperCase()))),
    [table.foreignKeys]
  );
  const correlatedByCol = useMemo(
    () => tableHelpers.buildCorrelatedColMap(tableCfg.correlatedGroups, tableCfg.lookupGroups),
    [tableCfg.correlatedGroups, tableCfg.lookupGroups]
  );
  const templateNames = Object.keys(config.templates ?? {});
  const parentOptions = tableHelpers.getParentTableOptions(table, tableKey);
  const childTables = useMemo(() => tableHelpers.getChildTables(allTables, tableKey), [allTables, tableKey]);
  const allColNames = table.columns.filter((c) => !c.identity && !c.computed && !c.temporal).map((c) => c.name);
  const rowStrategy: 'fixed' | 'perParent' =
    tableCfg.minPerParent != null && tableCfg.maxPerParent != null ? 'perParent' : 'fixed';
  const rowDriver = tableHelpers.getRowCountDriver(tableCfg, parentOptions);

  function openColumnInspector(colName: string) {
    setEditingColName(colName);
    setFocusedColName(colName);
  }

  function updateTableConfig(patch: Partial<TableConfig>) {
    onConfigChange({ ...config, tables: tableHelpers.withTableConfigPatch(config, table, tableKey, tableCfg, patch) });
  }

  function updateColumnRule(colName: string, patch: Partial<ColumnRuleConfig>) {
    const current = tableCfg.columns?.[colName] ?? {};
    updateTableConfig({ columns: { ...(tableCfg.columns ?? {}), [colName]: { ...current, ...patch } } });
  }

  function resetColumnRule(colName: string) {
    const nextCols = { ...(tableCfg.columns ?? {}) };
    delete nextCols[colName];
    updateTableConfig({ columns: nextCols });
  }

  function handleAddColumnCheck(name: string, expression: string) {
    onConfigChange(tableHelpers.buildColumnCheckConfig(config, table, tableKey, tableCfg, name, expression));
  }

  function handleRemoveColumnCheck(idx: number) {
    onConfigChange(tableHelpers.removeColumnCheckConfig(config, table, tableKey, tableCfg, idx));
  }

  function handleTabChange(nextTab: string) {
    setAdvancedTab(nextTab);
    if (nextTab !== 'columns') setEditingColName(null);
  }

  async function handleSave() {
    setSaving(true);
    try {
      await onSaveConfig(config);
    } finally {
      setSaving(false);
    }
  }

  async function handlePreview() {
    setPreviewLoading(true);
    try {
      setPreview(await api.previewTable(workspace, tableKey, 8, config));
    } catch (e) {
      notifications.show({ title: 'Preview failed', message: String(e), color: 'red' });
    } finally {
      setPreviewLoading(false);
    }
  }

  async function handleUploadSeedFile(file: File | null) {
    if (!file) return;
    try {
      const res = await api.uploadSeedFile(workspace, file);
      updateTableConfig({ seedFile: res.seedFile });
      notifications.show({ title: 'Seed CSV uploaded', message: res.seedFile, color: 'teal' });
    } catch (e) {
      notifications.show({ title: 'Upload failed', message: String(e), color: 'red' });
    }
  }

  const filteredColumns = useMemo(
    () =>
      tableHelpers.filterTableColumns(
        table.columns,
        table.checkConstraints,
        tableCfg.columns,
        colSearch,
        colFilter,
        pkColSet,
        fkColSet,
        correlatedByCol
      ),
    [table.columns, table.checkConstraints, tableCfg.columns, colSearch, colFilter, pkColSet, fkColSet, correlatedByCol]
  );
  const editingCol = editingColName ? (table.columns.find((c) => c.name === editingColName) ?? null) : null;
  const editingRule: ColumnRuleConfig = editingCol ? (tableCfg.columns?.[editingCol.name] ?? {}) : {};
  const liveConfigSignature = useMemo(() => JSON.stringify(tableCfg), [tableCfg]);
  const latestConfigRef = useRef(config);
  latestConfigRef.current = config;

  // Real-time debounced sample preview whenever a column is open in the Live Inspector
  useEffect(() => {
    if (!editingColName || !liveConfigSignature) return;
    const reqId = ++previewReqRef.current;
    const timer = window.setTimeout(async () => {
      setPreviewLoading(true);
      try {
        const res = await api.previewTable(workspace, tableKey, 6, latestConfigRef.current);
        if (previewReqRef.current === reqId) setPreview(res);
      } catch {
        // Silent background preview fallback; explicit Preview button surfaces errors
      } finally {
        if (previewReqRef.current === reqId) setPreviewLoading(false);
      }
    }, 360);
    return () => window.clearTimeout(timer);
  }, [editingColName, workspace, tableKey, liveConfigSignature]);

  // Keyboard-first column navigation (j/k or ArrowDown/ArrowUp, Enter to inspect, Esc to close)
  useEffect(() => {
    if (advancedTab !== 'columns') return;
    const editableNames = filteredColumns
      .filter((c) => canEdit && !c.systemManaged && !fkColSet.has(c.name.toUpperCase()))
      .map((c) => c.name);
    if (editableNames.length === 0) return;

    function onKeyDown(e: KeyboardEvent) {
      if (tableHelpers.isEditableInputTarget(e.target as HTMLElement | null) || e.metaKey || e.ctrlKey || e.altKey)
        return;
      const action = tableHelpers.resolveColumnKeyboardAction(e.key, editableNames, editingColName, focusedColName);
      if (!action) return;
      e.preventDefault();
      if (action.nextFocused !== undefined) setFocusedColName(action.nextFocused);
      if (action.nextEditing !== undefined) setEditingColName(action.nextEditing);
    }

    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [advancedTab, filteredColumns, canEdit, fkColSet, editingColName, focusedColName]);

  return (
    <Stack gap="md">
      {/* Top Table Settings Header Band (frameless, avoids stacked bordered boxes) */}
      <TableStudioHeaderBand
        table={table}
        tableCfg={tableCfg}
        config={config}
        isDirty={isDirty}
        canEdit={canEdit}
        hideInlineSaveActions={hideInlineSaveActions}
        saving={saving}
        previewLoading={previewLoading}
        activeRuleBadges={activeRuleBadges}
        advancedTab={advancedTab}
        parentOptions={parentOptions}
        rowStrategy={rowStrategy}
        rowDriver={rowDriver}
        onPreview={() => void handlePreview()}
        onRevert={() => {
          onRevertConfig();
          setPreview(null);
        }}
        onSave={() => void handleSave()}
        onToggleBusinessRulesTab={() => handleTabChange(advancedTab === 'invariants' ? 'columns' : 'invariants')}
        onUpdateTableConfig={updateTableConfig}
        onUploadSeedFile={(file) => void handleUploadSeedFile(file)}
      />

      {tableCfg.mode === 'SKIP' && (
        <Alert color="gray" title="This table will be skipped">
          SDG will not generate or insert rows here (useful for trigger-populated audit tables).
        </Alert>
      )}

      {/* Single-Row Top-Level Table Workspace Tabs + Live Split-Pane Studio */}
      <div id="sdg-business-rules-section">
        <Tabs value={advancedTab} onChange={(v) => handleTabChange(v ?? 'columns')}>
          <Tabs.List mb="md" className="sdg-tabs-strip">
            <Tabs.Tab value="columns" leftSection={<Table2 size={14} aria-hidden="true" />}>
              Columns ({table.columns.length})
            </Tabs.Tab>
            <Tabs.Tab value="invariants" leftSection={<ShieldCheck size={14} aria-hidden="true" />}>
              Rules ({totalBusinessRules})
            </Tabs.Tab>
            <TableAdvancedTabTriggers tableCfg={tableCfg} />
          </Tabs.List>

          <Tabs.Panel value="columns">
            <Stack gap="sm" style={{ minWidth: 0 }}>
              <Group justify="space-between" wrap="wrap" gap="xs">
                <Group gap="xs" wrap="wrap">
                  <TextInput
                    size="xs"
                    w={240}
                    aria-label="Filter columns by name or type"
                    placeholder="Filter columns by name or type..."
                    leftSection={<Search size={13} aria-hidden="true" />}
                    value={colSearch}
                    onChange={(e) => setColSearch(e.currentTarget.value)}
                  />
                  {canEdit && (
                    <Group gap={4} visibleFrom="lg">
                      <Kbd size="xs">↑</Kbd>
                      <Kbd size="xs">↓</Kbd>
                      <Text size="11px" c="dimmed">
                        navigate ·
                      </Text>
                      <Kbd size="xs">↵</Kbd>
                      <Text size="11px" c="dimmed">
                        inspect
                      </Text>
                    </Group>
                  )}
                </Group>
                <SegmentedControl
                  size="xs"
                  value={colFilter}
                  onChange={(v) => setColFilter(v as tableHelpers.ColFilter)}
                  data={[
                    { label: `All (${table.columns.length})`, value: 'all' },
                    { label: 'Custom Rules', value: 'custom' },
                    { label: 'PK / FK', value: 'keys' },
                    { label: 'CHECK / ENUM', value: 'constrained' },
                  ]}
                />
              </Group>

              {filteredColumns.length === 0 ? (
                <Paper px="sm" py="md" radius="md" className="sdg-ledger-empty">
                  <Stack gap={6} align="center">
                    <Text size="xs" c="dimmed">
                      No columns match your filter.
                    </Text>
                    <Button
                      size="compact-xs"
                      variant="default"
                      onClick={() => {
                        setColSearch('');
                        setColFilter('all');
                      }}
                    >
                      Clear filters
                    </Button>
                  </Stack>
                </Paper>
              ) : (
                <section
                  // biome-ignore lint/a11y/noNoninteractiveTabindex: Keyboard-scrollable overflow data region (WCAG 2.1.1)
                  tabIndex={0}
                  aria-label={`Columns for ${table.id.name}`}
                  className="sdg-table-region sdg-ledger-frame"
                >
                  <Table highlightOnHover fz="xs" verticalSpacing="sm">
                    <Table.Thead>
                      <Table.Tr>
                        <Table.Th>Column</Table.Th>
                        <Table.Th>Type &amp; Constraints</Table.Th>
                        <Table.Th>Generation Rule</Table.Th>
                        {preview && !editingCol && <Table.Th>Sample Value</Table.Th>}
                        <Table.Th w={96} ta="right">
                          Action
                        </Table.Th>
                      </Table.Tr>
                    </Table.Thead>
                    <Table.Tbody>
                      {filteredColumns.map((col) => {
                        const rule = tableCfg.columns?.[col.name] ?? {};
                        const isPk = pkColSet.has(col.name.toUpperCase());
                        const isFk = fkColSet.has(col.name.toUpperCase());
                        const locked = col.systemManaged || isFk;
                        const summary = summarizeColumnRule(col, rule, table, fkColSet, correlatedByCol);
                        const sampleVal = preview?.rows?.[0]?.[col.name];
                        const isActiveRow = editingColName === col.name || focusedColName === col.name;

                        return (
                          <Table.Tr
                            key={col.name}
                            className={isActiveRow ? 'sdg-col-row-active' : undefined}
                            style={{ cursor: locked || !canEdit ? 'default' : 'pointer' }}
                            onClick={() => {
                              if (!locked && canEdit) openColumnInspector(col.name);
                            }}
                          >
                            <Table.Td>
                              <Group gap={6} wrap="nowrap">
                                {isPk ? (
                                  <KeyRound size={13} color="var(--mantine-color-orange-6)" />
                                ) : isFk ? (
                                  <Link2 size={13} color="var(--mantine-color-indigo-5)" />
                                ) : null}
                                <Text size="xs" fw={600}>
                                  {col.name}
                                </Text>
                              </Group>
                            </Table.Td>
                            <Table.Td>
                              <Group gap={5} wrap="wrap">
                                <Text size="xs" ff="monospace" c="dimmed">
                                  {formatSqlType(col)}
                                </Text>
                                {!col.nullable && (
                                  <Badge size="xs" variant="outline" color="gray">
                                    NOT NULL
                                  </Badge>
                                )}
                                {col.identity && (
                                  <Badge size="xs" variant="light" color="gray">
                                    IDENTITY
                                  </Badge>
                                )}
                                {(rule.nullRate ?? 0) > 0 && (
                                  <Badge size="xs" variant="light" color="orange">
                                    {Math.round((rule.nullRate ?? 0) * 100)}% null
                                  </Badge>
                                )}
                              </Group>
                            </Table.Td>
                            <Table.Td>
                              <Group gap={6} wrap="nowrap">
                                <Badge
                                  size="xs"
                                  color={summary.color}
                                  variant={summary.color === 'indigo' ? 'light' : 'default'}
                                  style={{ flexShrink: 0 }}
                                >
                                  {summary.badge}
                                </Badge>
                                <Text
                                  size="xs"
                                  c="dimmed"
                                  ff="monospace"
                                  truncate
                                  maw={editingCol && isWideStudio ? 170 : 320}
                                  title={summary.detail}
                                >
                                  {summary.detail}
                                </Text>
                              </Group>
                            </Table.Td>
                            {preview && !editingCol && (
                              <Table.Td ff="monospace">
                                <Text size="xs" truncate maw={170}>
                                  {sampleVal == null ? (
                                    <Text span c="dimmed" fs="italic">
                                      NULL
                                    </Text>
                                  ) : (
                                    String(sampleVal)
                                  )}
                                </Text>
                              </Table.Td>
                            )}
                            <Table.Td ta="right">
                              {locked ? (
                                <Tooltip
                                  label={
                                    isFk ? 'Managed automatically by Foreign Key relationship' : 'System-managed column'
                                  }
                                >
                                  <Badge size="xs" color="gray" variant="light" leftSection={<Lock size={10} />}>
                                    Managed
                                  </Badge>
                                </Tooltip>
                              ) : canEdit ? (
                                <Button
                                  size="compact-xs"
                                  variant={editingColName === col.name ? 'light' : 'subtle'}
                                  color="indigo"
                                  leftSection={<SlidersHorizontal size={12} />}
                                  onClick={(e) => {
                                    e.stopPropagation();
                                    openColumnInspector(col.name);
                                  }}
                                >
                                  {editingColName === col.name ? 'Editing' : 'Edit'}
                                </Button>
                              ) : (
                                <Badge size="xs" color="gray" variant="outline" leftSection={<Lock size={10} />}>
                                  Read-only
                                </Badge>
                              )}
                            </Table.Td>
                          </Table.Tr>
                        );
                      })}
                    </Table.Tbody>
                  </Table>
                </section>
              )}
            </Stack>
          </Tabs.Panel>

          <Tabs.Panel value="invariants">
            <BusinessRulesPanel
              workspace={workspace}
              projectConfig={config}
              table={table}
              allTables={allTables}
              tableConfig={tableCfg}
              canEdit={canEdit}
              focusSection={focusRuleSection}
              onUpdateTableConfig={updateTableConfig}
              onAddInvariant={(inv) => onConfigChange({ ...config, invariants: [...(config.invariants ?? []), inv] })}
              onJumpToTable={onJumpToTable}
            />
          </Tabs.Panel>

          <TableAdvancedTabPanels
            workspace={workspace}
            table={table}
            tableKey={tableKey}
            tableCfg={tableCfg}
            allColNames={allColNames}
            childTables={childTables}
            canEdit={canEdit}
            onUpdateTableConfig={updateTableConfig}
            onSwitchToLookups={() => handleTabChange('lookups')}
          />
        </Tabs>
      </div>

      {/* Live Sample Preview Card */}
      {preview && (
        <SamplePreviewCard
          preview={preview}
          activeColumn={editingColName}
          onSelectColumn={(colName) => {
            const colDef = table.columns.find((c) => c.name === colName);
            if (colDef && canEdit && !colDef.systemManaged && !fkColSet.has(colDef.name.toUpperCase())) {
              handleTabChange('columns');
              openColumnInspector(colDef.name);
            }
          }}
          onHide={() => setPreview(null)}
        />
      )}

      <ColumnInspectorPanel
        editingCol={editingCol}
        editingRule={editingRule}
        isWideStudio={Boolean(isWideStudio)}
        isColumnsTab={advancedTab === 'columns'}
        table={table}
        tableKey={tableKey}
        tableCfg={tableCfg}
        canEdit={canEdit}
        templateNames={templateNames}
        preview={preview}
        previewLoading={previewLoading}
        validationIssues={validationIssues}
        onApplyFix={onApplyFix}
        onRefreshPreview={() => void handlePreview()}
        onUpdateColumnRule={updateColumnRule}
        onResetColumnRule={resetColumnRule}
        onUpdateTableConfig={updateTableConfig}
        onAddColumnCheck={handleAddColumnCheck}
        onRemoveColumnCheck={handleRemoveColumnCheck}
        onClose={() => setEditingColName(null)}
      />
    </Stack>
  );
}
