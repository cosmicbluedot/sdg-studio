import { Badge, Button, Card, Group, Paper, Stack, Switch, Tabs, Text } from '@mantine/core';
import { FolderKanban, Link2, SlidersHorizontal, Table2, X } from 'lucide-react';
import { useEffect, useMemo, useRef, useState } from 'react';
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

export { dataSourceColor } from './sources/sourceHelpers';

type SourcesExplorerTab = 'scope' | 'all' | 'mappings';

interface DataSourcesViewProps {
  workspace: string;
  schema: SchemaResponse;
  config: ProjectConfig;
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
  onSelectTable: (tableKey: string, focusSection?: BusinessRuleSectionId) => void;
}

export function DataSourcesView({
  workspace,
  schema,
  config,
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
  onSelectTable,
}: DataSourcesViewProps) {
  const tables = useMemo(() => schema.tables ?? [], [schema.tables]);
  const dataSources = useMemo(() => schema.dataSources ?? [], [schema.dataSources]);
  const mappings = useMemo(() => config.logicalForeignKeys ?? [], [config.logicalForeignKeys]);
  const projectScope = useMemo(() => resolveProjectScope(tables, config.projectTables), [tables, config.projectTables]);

  const [activeTab, setActiveTab] = useState<SourcesExplorerTab>(() => (projectScope.hasScope ? 'scope' : 'all'));
  const [includeFkParents, setIncludeFkParents] = useState(true);
  const [tableSearch, setTableSearch] = useState('');
  const [dsFilter, setDsFilter] = useState<string>('ALL');
  const [schemaFilter, setSchemaFilter] = useState<string>('ALL');
  const [roleFilter, setRoleFilter] = useState<TableRoleFilter>('all');
  const [viewMode, setViewMode] = useState<TableViewMode>(() => (tables.length > 24 ? 'list' : 'cards'));
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(25);
  const [checkedIds, setCheckedIds] = useState<Set<string>>(() => new Set());
  const [smartStripDismissed, setSmartStripDismissed] = useState(false);

  const initialScopeRef = useRef(projectScope.hasScope);
  initialScopeRef.current = projectScope.hasScope;
  const tableCountRef = useRef(tables.length);
  tableCountRef.current = tables.length;

  // Reset tab, filters, pagination, smart strip dismissal, and default view mode only when switching projects
  useEffect(() => {
    if (!workspace) return;
    setActiveTab(initialScopeRef.current ? 'scope' : 'all');
    setViewMode(tableCountRef.current > 24 ? 'list' : 'cards');
    setPage(1);
    setCheckedIds(new Set());
    setSchemaFilter('ALL');
    setDsFilter('ALL');
    setRoleFilter('all');
    setSmartStripDismissed(false);
  }, [workspace]);

  const schemas = useMemo(() => extractDistinctSchemas(tables), [tables]);

  const scopeTabTables = useMemo(() => {
    if (!projectScope.hasScope) return [];
    return tables.filter((t) => {
      const fq = formatTableId(t.id);
      if (projectScope.coreIds.has(fq)) return true;
      return includeFkParents && projectScope.fkDepIds.has(fq);
    });
  }, [tables, projectScope, includeFkParents]);

  const baseTablesForTab = activeTab === 'scope' ? scopeTabTables : tables;

  const filteredTables = useMemo(() => {
    const q = tableSearch.trim();
    const qLower = q.toLowerCase();
    return baseTablesForTab.filter((t) => {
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
  }, [baseTablesForTab, dataSources.length, dsFilter, schemaFilter, roleFilter, tableSearch, config, projectScope]);

  const tablesWithRulesCount = useMemo(
    () => baseTablesForTab.filter((t) => getTableRuleBadges(t, config).length > 0).length,
    [baseTablesForTab, config]
  );

  const totalTablesWithRulesCount = useMemo(
    () => tables.filter((t) => getTableRuleBadges(t, config).length > 0).length,
    [tables, config]
  );

  const suggestedCrossMappings = useMemo(
    () => computeSuggestedCrossMappings(tables, dataSources.length, mappings),
    [tables, dataSources.length, mappings]
  );

  function handleTabChange(next: string | null) {
    const tab = (next ?? 'all') as SourcesExplorerTab;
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

  const explorerNode = (
    <TableExplorerSection
      totalTableCount={tables.length}
      filteredTables={filteredTables}
      dataSources={dataSources}
      schemas={schemas}
      config={config}
      projectScope={projectScope}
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
    />
  );

  const scopeTabLabel = projectScope.hasScope
    ? `Project Scope (${projectScope.coreIds.size.toLocaleString()}${
        projectScope.fkDepIds.size > 0 ? ` + ${projectScope.fkDepIds.size} FK` : ''
      })`
    : 'Project Scope (0)';

  const showViewToggle = tables.length > 0 && (activeTab === 'all' || (activeTab === 'scope' && projectScope.hasScope));
  const primaryDs = dataSources[0];
  const primaryDsId = dataSources.length > 1 ? primaryDs?.id : undefined;
  const showPostImportStrip =
    tables.length > 0 &&
    totalTablesWithRulesCount === 0 &&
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
        <Card withBorder shadow="xs" padding="md">
          <Tabs value={activeTab} onChange={handleTabChange}>
            <Group justify="space-between" align="center" mb="md" wrap="wrap" gap="xs">
              <Tabs.List style={{ flexWrap: 'nowrap', overflowX: 'auto' }}>
                <Tabs.Tab value="scope" leftSection={<FolderKanban size={14} aria-hidden="true" />}>
                  {scopeTabLabel}
                </Tabs.Tab>
                <Tabs.Tab value="all" leftSection={<Table2 size={14} aria-hidden="true" />}>
                  All Tables ({tables.length.toLocaleString()})
                </Tabs.Tab>
                <Tabs.Tab value="mappings" leftSection={<Link2 size={14} aria-hidden="true" />}>
                  Logical &amp; Cross-DB Mappings ({mappings.length})
                  {suggestedCrossMappings.length > 0 && (
                    <Badge size="xs" color="indigo" variant="filled" ml={6}>
                      {suggestedCrossMappings.length} suggested
                    </Badge>
                  )}
                </Tabs.Tab>
              </Tabs.List>

              {showViewToggle && <TableExplorerViewToggle viewMode={viewMode} onChange={setViewMode} />}
            </Group>

            <Tabs.Panel value="scope">
              {!projectScope.hasScope ? (
                <Paper withBorder p="lg" radius="md" style={{ background: 'var(--sdg-surface-subtle)' }}>
                  <Stack gap="sm" align="center" ta="center" maw={560} mx="auto">
                    <Badge size="sm" variant="light" color="gray">
                      No Scope Filter Active
                    </Badge>
                    <Text size="sm" fw={700}>
                      All {tables.length.toLocaleString()} table{tables.length === 1 ? '' : 's'} are included by default
                    </Text>
                    <Text size="xs" c="dimmed">
                      Project Scope is an optional shortlist for large databases (e.g., 500–3,000 tables). Until you add
                      tables here, <strong>Schema</strong>, <strong>Graph</strong>, <strong>Generate</strong>, and{' '}
                      <strong>Copy &amp; Mask</strong> operate on every table in your data sources automatically.
                    </Text>
                    <Group gap="xs" justify="center" wrap="wrap" mt={4}>
                      <Button
                        size="xs"
                        color="indigo"
                        leftSection={<Table2 size={13} aria-hidden="true" />}
                        onClick={() => handleTabChange('all')}
                      >
                        Browse All {tables.length.toLocaleString()} Tables
                      </Button>
                      {canEdit && onOpenScopeModal && tables.length > 1 && (
                        <Button
                          size="xs"
                          variant="default"
                          leftSection={<SlidersHorizontal size={13} aria-hidden="true" />}
                          onClick={onOpenScopeModal}
                        >
                          Bulk Scope (Wildcard / Paste)
                        </Button>
                      )}
                    </Group>
                  </Stack>
                </Paper>
              ) : (
                <Stack gap="sm">
                  <Paper withBorder p="xs" radius="md" style={{ background: 'var(--sdg-surface-subtle)' }}>
                    <Group justify="space-between" align="center" wrap="wrap" gap="xs">
                      <Group gap="xs" wrap="wrap">
                        <Text size="xs" fw={700}>
                          Project Scope Focus
                        </Text>
                        <Badge size="xs" color="indigo" variant="filled">
                          {projectScope.coreIds.size.toLocaleString()} Core
                        </Badge>
                        {projectScope.fkDepIds.size > 0 && (
                          <Badge size="xs" color="teal" variant="light">
                            +{projectScope.fkDepIds.size} Auto FK Parent
                            {projectScope.fkDepIds.size === 1 ? '' : 's'}
                          </Badge>
                        )}
                        <Text size="xs" c="dimmed">
                          Schema, Graph, Generate, and Copy &amp; Mask default to these tables.
                        </Text>
                      </Group>

                      <Group gap="xs" wrap="wrap">
                        {projectScope.fkDepIds.size > 0 && (
                          <Switch
                            size="xs"
                            label={`Show +${projectScope.fkDepIds.size} FK Parents`}
                            checked={includeFkParents}
                            onChange={(e) => {
                              setIncludeFkParents(e.currentTarget.checked);
                              setPage(1);
                            }}
                          />
                        )}
                        {canEdit && onOpenScopeModal && tables.length > 1 && (
                          <Button
                            size="compact-xs"
                            variant="light"
                            color="indigo"
                            leftSection={<SlidersHorizontal size={12} aria-hidden="true" />}
                            onClick={onOpenScopeModal}
                          >
                            Bulk Paste / Wildcard Scope
                          </Button>
                        )}
                        {canEdit && onUpdateProjectScope && (
                          <Button
                            size="compact-xs"
                            variant="subtle"
                            color="gray"
                            leftSection={<X size={12} aria-hidden="true" />}
                            onClick={() => void onUpdateProjectScope([])}
                          >
                            Clear Scope
                          </Button>
                        )}
                      </Group>
                    </Group>
                  </Paper>
                  {activeTab === 'scope' ? explorerNode : null}
                </Stack>
              )}
            </Tabs.Panel>

            <Tabs.Panel value="all">{activeTab === 'all' ? explorerNode : null}</Tabs.Panel>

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
        </Card>
      )}
    </Stack>
  );
}
