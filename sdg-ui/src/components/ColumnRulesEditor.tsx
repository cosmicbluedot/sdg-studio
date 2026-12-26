import { Alert, Group, Kbd, SegmentedControl, Stack, Tabs, Text, TextInput } from '@mantine/core';
import { useMediaQuery } from '@mantine/hooks';
import { notifications } from '@mantine/notifications';
import { Search, ShieldCheck, Table2 } from 'lucide-react';
import { useEffect, useMemo, useRef, useState } from 'react';
import { api } from '../api';
import { useMicroPreview } from '../hooks/useMicroPreview';
import {
  type ColumnRuleConfig,
  formatTableId,
  type ProjectConfig,
  type TableConfig,
  type TableDef,
  type ValidationIssue,
  type ValidationQuickFix,
} from '../types';
import { type BusinessRuleSectionId, BusinessRulesPanel } from './BusinessRulesPanel';
import { ColumnInspectorPanel } from './tables/ColumnInspectorPanel';
import { ColumnLedgerTable } from './tables/ColumnLedgerTable';
import * as tableHelpers from './tables/datePreview';
import { TableAdvancedTabPanels, TableAdvancedTabTriggers, type TableCapabilityKey } from './tables/TableAdvancedTabs';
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
  const [saving, setSaving] = useState(false);
  const [advancedTab, setAdvancedTab] = useState<string>(() => (focusRuleSection ? 'invariants' : 'columns'));
  const [revealedTabs, setRevealedTabs] = useState<Set<TableCapabilityKey>>(() => new Set());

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
      setRevealedTabs(new Set());
    }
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

  function handleRevealAndSelectTab(tab: TableCapabilityKey) {
    setRevealedTabs((prev) => {
      if (prev.has(tab)) return prev;
      const next = new Set(prev);
      next.add(tab);
      return next;
    });
    handleTabChange(tab);
  }

  async function handleSave() {
    setSaving(true);
    try {
      await onSaveConfig(config);
    } finally {
      setSaving(false);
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

  const microPreview = useMicroPreview({
    workspace,
    focusTable: tableKey,
    tableConfig: tableCfg,
    seed: config.seed,
    rows: 5,
    includeSavedBaseline: true,
    enabled: editingCol != null,
  });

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
      <TableStudioHeaderBand
        table={table}
        tableCfg={tableCfg}
        config={config}
        isDirty={isDirty}
        canEdit={canEdit}
        hideInlineSaveActions={hideInlineSaveActions}
        saving={saving}
        activeRuleBadges={activeRuleBadges}
        advancedTab={advancedTab}
        parentOptions={parentOptions}
        rowStrategy={rowStrategy}
        rowDriver={rowDriver}
        onRevert={onRevertConfig}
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

      <div id="sdg-business-rules-section">
        <Tabs value={advancedTab} onChange={(v) => handleTabChange(v ?? 'columns')}>
          <Tabs.List mb="md" className="sdg-tabs-strip">
            <Tabs.Tab value="columns" leftSection={<Table2 size={14} aria-hidden="true" />}>
              Columns ({table.columns.length})
            </Tabs.Tab>
            <Tabs.Tab value="invariants" leftSection={<ShieldCheck size={14} aria-hidden="true" />}>
              Rules ({totalBusinessRules})
            </Tabs.Tab>
            <TableAdvancedTabTriggers
              tableCfg={tableCfg}
              activeTab={advancedTab}
              revealedTabs={revealedTabs}
              onRevealAndSelectTab={handleRevealAndSelectTab}
            />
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

              <ColumnLedgerTable
                table={table}
                tableCfg={tableCfg}
                filteredColumns={filteredColumns}
                pkColSet={pkColSet}
                fkColSet={fkColSet}
                correlatedByCol={correlatedByCol}
                editingColName={editingColName}
                focusedColName={focusedColName}
                isWideStudio={Boolean(isWideStudio)}
                canEdit={canEdit}
                onInspectColumn={openColumnInspector}
                onClearFilters={() => {
                  setColSearch('');
                  setColFilter('all');
                }}
              />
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
            onSwitchToLookups={() => handleRevealAndSelectTab('lookups')}
          />
        </Tabs>
      </div>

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
        microPreview={microPreview.data}
        microPreviewError={microPreview.error}
        previewLoading={microPreview.loading}
        validationIssues={validationIssues}
        onApplyFix={onApplyFix}
        onRefreshPreview={microPreview.refresh}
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
