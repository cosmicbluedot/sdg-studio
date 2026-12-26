import { Badge, Group, Stack, Tabs } from '@mantine/core';
import { Link2, Table2 } from 'lucide-react';
import { lazy, Suspense, useEffect, useMemo, useRef, useState } from 'react';
import {
  type DialectType,
  formatTableId,
  type ProjectConfig,
  resolveProjectScope,
  type SchemaResponse,
} from '../types';
import type { BusinessRuleSectionId } from './BusinessRulesPanel';
import { DataSourceCardsSection } from './sources/DataSourceCardsSection';
import { LogicalMappingsSection } from './sources/LogicalMappingsSection';
import { Day0OnboardingGrid, PostImportSmartStrip } from './sources/SourcesOnboardingSection';
import {
  computeSuggestedCrossMappings,
  getTableRuleBadges,
  type TableRoleFilter,
  type TableViewMode,
} from './sources/sourceHelpers';
import { TableExplorerSection, TableExplorerViewToggle } from './sources/TableExplorerSection';
import { extractDistinctSchemas, matchesTablePattern } from './sources/tableScopeMatch';

const WorkspaceTableRulesDrawer = lazy(() =>
  import('./rules/WorkspaceTableRulesDrawer').then((m) => ({ default: m.WorkspaceTableRulesDrawer }))
);

export { dataSourceColor } from './sources/sourceHelpers';

type SourcesExplorerTab = 'tables' | 'mappings';
type ScopeViewMode = 'scoped' | 'all';

interface DataSourcesViewProps {
  workspace: string;
  schema: SchemaResponse;
  config: ProjectConfig;
  isDirty?: boolean;
  canEdit?: boolean;
  onRefresh: () => Promise<void>;
  onOpenUploadDdl: (dataSourceId?: string) => void;
  onOpenLiveDb: (dataSourceId?: string, dialect?: DialectType) => void;
  onOpenSmartRules?: () => void;
  onOpenZeroPiiProfiler?: () => void;
  onOpenAutoPii?: () => void;
  onOpenViewSynthesis?: () => void;
  onOpenScopeModal?: () => void;
  onUpdateProjectScope?: (nextProjectTables: string[]) => Promise<void> | void;
  onConfigChange?: (updated: ProjectConfig) => void;
  onSaveConfig?: (updated: ProjectConfig) => Promise<void>;
  onSelectTable: (tableKey: string, focusSection?: BusinessRuleSectionId) => void;
}

export function DataSourcesView({
  workspace,
  schema,
  config,
  isDirty = false,
  canEdit = true,
  onRefresh,
  onOpenUploadDdl,
  onOpenLiveDb,
  onOpenSmartRules,
  onOpenZeroPiiProfiler,
  onOpenAutoPii,
  onOpenViewSynthesis,
  onOpenScopeModal,
  onUpdateProjectScope,
  onConfigChange,
  onSaveConfig,
  onSelectTable,
}: DataSourcesViewProps) {
  const tables = useMemo(() => schema.tables ?? [], [schema.tables]);
  const dataSources = useMemo(() => schema.dataSources ?? [], [schema.dataSources]);
  const mappings = useMemo(() => config.logicalForeignKeys ?? [], [config.logicalForeignKeys]);
  const projectScope = useMemo(() => resolveProjectScope(tables, config.projectTables), [tables, config.projectTables]);

  const [activeTab, setActiveTab] = useState<SourcesExplorerTab>('tables');
  const [scopeView, setScopeView] = useState<ScopeViewMode>(() => (projectScope.hasScope ? 'scoped' : 'all'));
  const [includeFkParents, setIncludeFkParents] = useState(true);
  const [tableSearch, setTableSearch] = useState('');
  const [dsFilter, setDsFilter] = useState<string>('ALL');
  const [schemaFilter, setSchemaFilter] = useState<string>('ALL');
  const [roleFilter, setRoleFilter] = useState<TableRoleFilter>('all');
  const [viewMode, setViewMode] = useState<TableViewMode>('list');
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(25);
  const [checkedIds, setCheckedIds] = useState<Set<string>>(() => new Set());
  const [smartStripDismissed, setSmartStripDismissed] = useState(false);
  const [rulesDrawerState, setRulesDrawerState] = useState<{
    tableKey: string;
    section: BusinessRuleSectionId | null;
  } | null>(null);

  const initialScopeRef = useRef(projectScope.hasScope);
  initialScopeRef.current = projectScope.hasScope;

  useEffect(() => {
    if (!workspace) return;
    setActiveTab('tables');
    setScopeView(initialScopeRef.current ? 'scoped' : 'all');
    setViewMode('list');
    setPage(1);
    setCheckedIds(new Set());
    setSchemaFilter('ALL');
    setDsFilter('ALL');
    setRoleFilter('all');
    setSmartStripDismissed(false);
    setRulesDrawerState(null);
  }, [workspace]);

  const effectiveScopeView: ScopeViewMode = projectScope.hasScope ? scopeView : 'all';
  const schemas = useMemo(() => extractDistinctSchemas(tables), [tables]);

  const baseTablesForView = useMemo(() => {
    if (effectiveScopeView === 'all' || !projectScope.hasScope) return tables;
    return tables.filter((t) => {
      const fq = formatTableId(t.id);
      if (projectScope.coreIds.has(fq)) return true;
      return includeFkParents && projectScope.fkDepIds.has(fq);
    });
  }, [tables, effectiveScopeView, projectScope, includeFkParents]);

  const filteredTables = useMemo(() => {
    const q = tableSearch.trim();
    const qLower = q.toLowerCase();
    return baseTablesForView.filter((t) => {
      const fq = formatTableId(t.id);
      if (dataSources.length > 1 && dsFilter !== 'ALL' && t.id.dataSource !== dsFilter) return false;
      const schemaKey = t.id.schema?.trim() || '(default)';
      if (schemaFilter !== 'ALL' && schemaKey !== schemaFilter) return false;

      const extFks = t.foreignKeys.filter((fk) => formatTableId(fk.targetTable) !== fq);
      const ruleBadges = getTableRuleBadges(t, config);
      if (roleFilter === 'in_scope' && !(projectScope.hasScope && projectScope.coreIds.has(fq))) return false;
      if (roleFilter === 'rules' && ruleBadges.length === 0) return false;
      if (roleFilter === 'roots' && extFks.length > 0) return false;
      if (roleFilter === 'children' && extFks.length === 0) return false;

      if (!q) return true;
      return (
        matchesTablePattern(fq, q) ||
        matchesTablePattern(t.id.name, q) ||
        (t.id.schema ?? '').toLowerCase().includes(qLower) ||
        (t.id.dataSource ?? '').toLowerCase().includes(qLower) ||
        ruleBadges.some((b) => b.label.toLowerCase().includes(qLower))
      );
    });
  }, [baseTablesForView, dataSources.length, dsFilter, schemaFilter, roleFilter, tableSearch, config, projectScope]);

  const tablesWithRulesCount = useMemo(
    () => baseTablesForView.filter((t) => getTableRuleBadges(t, config).length > 0).length,
    [baseTablesForView, config]
  );

  const totalTablesWithRulesCount = useMemo(
    () => tables.filter((t) => getTableRuleBadges(t, config).length > 0).length,
    [tables, config]
  );

  const configuredTableEntriesCount = Object.keys(config.tables ?? {}).length;

  const suggestedCrossMappings = useMemo(
    () => computeSuggestedCrossMappings(tables, dataSources.length, mappings),
    [tables, dataSources.length, mappings]
  );

  function handleTabChange(next: string | null) {
    const tab = (next ?? 'tables') as SourcesExplorerTab;
    setActiveTab(tab);
    setPage(1);
    setCheckedIds(new Set());
  }

  function handleToggleTableScope(fq: string) {
    if (!onUpdateProjectScope) return;
    const current = projectScope.hasScope ? new Set(projectScope.coreIds) : new Set<string>();
    if (current.has(fq)) current.delete(fq);
    else current.add(fq);
    void onUpdateProjectScope(Array.from(current).sort((a, b) => a.localeCompare(b)));
  }

  function handleBulkAddScope(ids: string[]) {
    if (!onUpdateProjectScope || ids.length === 0) return;
    const next = projectScope.hasScope ? new Set(projectScope.coreIds) : new Set<string>();
    for (const id of ids) next.add(id);
    setCheckedIds(new Set());
    void onUpdateProjectScope(Array.from(next).sort((a, b) => a.localeCompare(b)));
  }

  function handleBulkRemoveScope(ids: string[]) {
    if (!onUpdateProjectScope || ids.length === 0 || !projectScope.hasScope) return;
    const next = new Set(projectScope.coreIds);
    for (const id of ids) next.delete(id);
    setCheckedIds(new Set());
    void onUpdateProjectScope(Array.from(next).sort((a, b) => a.localeCompare(b)));
  }

  function handleToggleCheck(fq: string) {
    setCheckedIds((prev) => {
      const next = new Set(prev);
      if (next.has(fq)) next.delete(fq);
      else next.add(fq);
      return next;
    });
  }

  const primaryDs = dataSources[0];
  const primaryDsId = dataSources.length > 1 ? primaryDs?.id : undefined;
  const showPostImportStrip =
    tables.length > 0 &&
    totalTablesWithRulesCount === 0 &&
    configuredTableEntriesCount === 0 &&
    !smartStripDismissed &&
    Boolean((canEdit && onOpenSmartRules) || onOpenAutoPii);

  return (
    <Stack gap="md">
      <DataSourceCardsSection
        workspace={workspace}
        dataSources={dataSources}
        tables={tables}
        tablesWithRulesCount={totalTablesWithRulesCount}
        projectScope={projectScope}
        canEdit={canEdit}
        dsFilter={dsFilter}
        onDsFilterChange={(val) => {
          setDsFilter(val);
          setPage(1);
        }}
        onRefresh={onRefresh}
        onOpenUploadDdl={onOpenUploadDdl}
        onOpenLiveDb={onOpenLiveDb}
        onOpenSmartRules={onOpenSmartRules}
        onOpenZeroPiiProfiler={onOpenZeroPiiProfiler}
        onOpenAutoPii={onOpenAutoPii}
        onOpenViewSynthesis={onOpenViewSynthesis}
        onOpenScopeModal={onOpenScopeModal}
      />

      {showPostImportStrip && (
        <PostImportSmartStrip
          tableCount={tables.length}
          canEdit={canEdit}
          onOpenSmartRules={onOpenSmartRules}
          onOpenAutoPii={onOpenAutoPii}
          onDismiss={() => setSmartStripDismissed(true)}
        />
      )}

      {tables.length === 0 ? (
        <Day0OnboardingGrid
          workspace={workspace}
          canEdit={canEdit}
          primaryDsId={primaryDsId}
          defaultDialect={primaryDs?.dialect ?? schema.dialect}
          onOpenUploadDdl={onOpenUploadDdl}
          onOpenLiveDb={onOpenLiveDb}
          onOpenZeroPiiProfiler={onOpenZeroPiiProfiler}
        />
      ) : (
        <Tabs keepMounted={false} value={activeTab} onChange={handleTabChange}>
          <Group justify="space-between" align="center" mb="sm" wrap="wrap" gap="xs">
            <Tabs.List className="sdg-tabs-strip" style={{ flexWrap: 'nowrap', overflowX: 'auto' }}>
              <Tabs.Tab value="tables" leftSection={<Table2 size={14} aria-hidden="true" />}>
                <Group gap={6} wrap="nowrap">
                  <span>Tables</span>
                  <Badge size="xs" variant="light" color="gray">
                    {tables.length.toLocaleString()}
                  </Badge>
                </Group>
              </Tabs.Tab>
              <Tabs.Tab value="mappings" leftSection={<Link2 size={14} aria-hidden="true" />}>
                <Group gap={6} wrap="nowrap">
                  <span>{dataSources.length > 1 ? 'Cross-DB & Logical Mappings' : 'Logical Mappings'}</span>
                  {mappings.length > 0 && (
                    <Badge size="xs" variant="light" color="gray">
                      {mappings.length}
                    </Badge>
                  )}
                  {suggestedCrossMappings.length > 0 && (
                    <Badge size="xs" color="indigo" variant="filled">
                      {suggestedCrossMappings.length} suggested
                    </Badge>
                  )}
                </Group>
              </Tabs.Tab>
            </Tabs.List>

            {activeTab === 'tables' && <TableExplorerViewToggle viewMode={viewMode} onChange={setViewMode} />}
          </Group>

          <Tabs.Panel value="tables">
            <TableExplorerSection
              totalTableCount={tables.length}
              filteredTables={filteredTables}
              dataSources={dataSources}
              schemas={schemas}
              config={config}
              projectScope={projectScope}
              scopeView={effectiveScopeView}
              onScopeViewChange={(next) => {
                setScopeView(next);
                setPage(1);
                setCheckedIds(new Set());
              }}
              includeFkParents={includeFkParents}
              onIncludeFkParentsChange={(checked) => {
                setIncludeFkParents(checked);
                setPage(1);
              }}
              onOpenScopeModal={onOpenScopeModal}
              onClearScope={onUpdateProjectScope ? () => void onUpdateProjectScope([]) : undefined}
              canEdit={canEdit}
              tablesWithRulesCount={tablesWithRulesCount}
              tableSearch={tableSearch}
              onTableSearchChange={(val) => {
                setTableSearch(val);
                setPage(1);
              }}
              dsFilter={dsFilter}
              onDsFilterChange={(val) => {
                setDsFilter(val);
                setPage(1);
              }}
              schemaFilter={schemaFilter}
              onSchemaFilterChange={(val) => {
                setSchemaFilter(val);
                setPage(1);
              }}
              roleFilter={roleFilter}
              onRoleFilterChange={(val) => {
                setRoleFilter(val);
                setPage(1);
              }}
              viewMode={viewMode}
              page={page}
              pageSize={pageSize}
              onPageChange={setPage}
              onPageSizeChange={(sz) => {
                setPageSize(sz);
                setPage(1);
              }}
              checkedIds={checkedIds}
              onToggleCheck={handleToggleCheck}
              onSelectIds={(ids) => setCheckedIds(new Set(ids))}
              onClearChecks={() => setCheckedIds(new Set())}
              onBulkAddScope={onUpdateProjectScope ? handleBulkAddScope : undefined}
              onBulkRemoveScope={onUpdateProjectScope ? handleBulkRemoveScope : undefined}
              onToggleTableScope={onUpdateProjectScope ? handleToggleTableScope : undefined}
              onSelectTable={onSelectTable}
              onOpenTableRules={
                onConfigChange ? (fq, sec) => setRulesDrawerState({ tableKey: fq, section: sec ?? null }) : undefined
              }
            />
          </Tabs.Panel>

          <Tabs.Panel value="mappings">
            <LogicalMappingsSection
              workspace={workspace}
              tables={tables}
              mappings={mappings}
              suggestedCrossMappings={suggestedCrossMappings}
              canEdit={canEdit}
              onRefresh={onRefresh}
            />
          </Tabs.Panel>
        </Tabs>
      )}

      {rulesDrawerState && onConfigChange && (
        <Suspense fallback={null}>
          <WorkspaceTableRulesDrawer
            opened
            workspace={workspace}
            tables={filteredTables}
            allTables={tables}
            activeTableKey={rulesDrawerState.tableKey}
            initialSection={rulesDrawerState.section}
            config={config}
            isDirty={isDirty}
            canEdit={canEdit}
            onSelectActiveTable={(nextKey) => {
              setRulesDrawerState({ tableKey: nextKey, section: null });
              const idx = filteredTables.findIndex((t) => formatTableId(t.id) === nextKey);
              if (idx >= 0) setPage(Math.floor(idx / pageSize) + 1);
            }}
            onConfigChange={onConfigChange}
            onSaveConfig={onSaveConfig}
            onOpenFullTable={(fq, sec) => {
              setRulesDrawerState(null);
              onSelectTable(fq, sec ?? undefined);
            }}
            onClose={() => setRulesDrawerState(null)}
          />
        </Suspense>
      )}
    </Stack>
  );
}
