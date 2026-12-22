import { useMemo, useState } from 'react';
import { Badge, Card, Group, Stack, Tabs } from '@mantine/core';
import { Link2, Table2 } from 'lucide-react';
import {
  formatTableId,
  resolveProjectScope,
  type DialectType,
  type ProjectConfig,
  type ProjectScopeFilter,
  type SchemaResponse,
} from '../types';
import type { BusinessRuleSectionId } from './BusinessRulesPanel';
import { DataSourceCardsSection } from './sources/DataSourceCardsSection';
import { LogicalMappingsSection } from './sources/LogicalMappingsSection';
import { TableExplorerSection, TableExplorerViewToggle } from './sources/TableExplorerSection';
import {
  computeSuggestedCrossMappings,
  getTableRuleBadges,
  type TableRoleFilter,
  type TableViewMode,
} from './sources/sourceHelpers';

export { dataSourceColor } from './sources/sourceHelpers';

interface DataSourcesViewProps {
  workspace: string;
  schema: SchemaResponse;
  config: ProjectConfig;
  canEdit?: boolean;
  onRefresh: () => Promise<void>;
  onOpenUploadDdl: (dataSourceId?: string) => void;
  onOpenLiveDb: (dataSourceId?: string, dialect?: DialectType) => void;
  onOpenZeroPiiProfiler?: () => void;
  onOpenAutoPii?: () => void;
  onOpenViewSynthesis?: () => void;
  onOpenScopeModal?: () => void;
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
  onOpenZeroPiiProfiler,
  onOpenAutoPii,
  onOpenViewSynthesis,
  onOpenScopeModal,
  onSelectTable,
}: DataSourcesViewProps) {
  const dataSources = useMemo(() => schema.dataSources ?? [], [schema.dataSources]);
  const mappings = useMemo(() => config.logicalForeignKeys ?? [], [config.logicalForeignKeys]);
  const projectScope = useMemo(
    () => resolveProjectScope(schema.tables ?? [], config.projectTables),
    [schema.tables, config.projectTables]
  );

  // Explorer UI state
  const [activeTab, setActiveTab] = useState<string>('tables');
  const [tableSearch, setTableSearch] = useState('');
  const [dsFilter, setDsFilter] = useState<string>('ALL');
  const [roleFilter, setRoleFilter] = useState<TableRoleFilter>('all');
  const [scopeFilter, setScopeFilter] = useState<ProjectScopeFilter>('project');
  const [viewMode, setViewMode] = useState<TableViewMode>(() => (schema.tables.length > 24 ? 'list' : 'cards'));

  const filteredTables = useMemo(() => {
    const q = tableSearch.trim().toLowerCase();
    return (schema.tables ?? []).filter((t) => {
      const fq = formatTableId(t.id);
      if (projectScope.hasScope && scopeFilter === 'project' && !projectScope.coreIds.has(fq)) return false;
      if (projectScope.hasScope && scopeFilter === 'with_fk' && !projectScope.corePlusFkIds.has(fq)) return false;
      if (dataSources.length > 1 && dsFilter !== 'ALL' && t.id.dataSource !== dsFilter) return false;

      const extFks = t.foreignKeys.filter((fk) => formatTableId(fk.targetTable) !== fq);
      const ruleBadges = getTableRuleBadges(t, config);
      if (roleFilter === 'rules' && ruleBadges.length === 0) return false;
      if (roleFilter === 'roots' && extFks.length > 0) return false;
      if (roleFilter === 'children' && extFks.length === 0) return false;

      if (!q) return true;
      return (
        t.id.name.toLowerCase().includes(q) ||
        (t.id.schema ?? '').toLowerCase().includes(q) ||
        (t.id.dataSource ?? '').toLowerCase().includes(q) ||
        ruleBadges.some((b) => b.label.toLowerCase().includes(q))
      );
    });
  }, [schema.tables, projectScope, scopeFilter, dataSources.length, dsFilter, roleFilter, tableSearch, config]);

  const tablesWithRulesCount = useMemo(
    () => (schema.tables ?? []).filter((t) => getTableRuleBadges(t, config).length > 0).length,
    [schema.tables, config]
  );

  const suggestedCrossMappings = useMemo(
    () => computeSuggestedCrossMappings(schema.tables, dataSources.length, mappings),
    [schema.tables, dataSources.length, mappings]
  );

  return (
    <Stack gap="md">
      {/* Compact Connected Data Sources Strip + Add Data Source Modal */}
      <DataSourceCardsSection
        workspace={workspace}
        dataSources={dataSources}
        tables={schema.tables}
        tablesWithRulesCount={tablesWithRulesCount}
        projectScope={projectScope}
        canEdit={canEdit}
        onRefresh={onRefresh}
        onOpenUploadDdl={onOpenUploadDdl}
        onOpenLiveDb={onOpenLiveDb}
        onOpenZeroPiiProfiler={onOpenZeroPiiProfiler}
        onOpenAutoPii={onOpenAutoPii}
        onOpenViewSynthesis={onOpenViewSynthesis}
        onOpenScopeModal={onOpenScopeModal}
      />

      {/* Main Workspace Tabs: Tables Explorer | Key Mappings */}
      <Card withBorder shadow="xs" padding="md">
        <Tabs value={activeTab} onChange={(v) => setActiveTab(v ?? 'tables')}>
          <Group justify="space-between" align="center" mb="md" wrap="wrap" gap="xs">
            <Tabs.List>
              <Tabs.Tab value="tables" leftSection={<Table2 size={14} />}>
                Tables ({filteredTables.length}
                {filteredTables.length !== schema.tables.length ? ` / ${schema.tables.length}` : ''})
              </Tabs.Tab>
              <Tabs.Tab value="mappings" leftSection={<Link2 size={14} />}>
                Logical &amp; Cross-DB Mappings ({mappings.length})
                {suggestedCrossMappings.length > 0 && (
                  <Badge size="xs" color="indigo" variant="filled" ml={6}>
                    {suggestedCrossMappings.length} suggested
                  </Badge>
                )}
              </Tabs.Tab>
            </Tabs.List>

            {activeTab === 'tables' && schema.tables.length > 0 && (
              <TableExplorerViewToggle viewMode={viewMode} onChange={setViewMode} />
            )}
          </Group>

          {/* TAB 1: MODERN TABLES EXPLORER */}
          <Tabs.Panel value="tables">
            <TableExplorerSection
              totalTableCount={schema.tables.length}
              filteredTables={filteredTables}
              dataSources={dataSources}
              config={config}
              projectScope={projectScope}
              tablesWithRulesCount={tablesWithRulesCount}
              tableSearch={tableSearch}
              onTableSearchChange={setTableSearch}
              dsFilter={dsFilter}
              onDsFilterChange={setDsFilter}
              scopeFilter={scopeFilter}
              onScopeFilterChange={setScopeFilter}
              roleFilter={roleFilter}
              onRoleFilterChange={setRoleFilter}
              viewMode={viewMode}
              onSelectTable={onSelectTable}
            />
          </Tabs.Panel>

          {/* TAB 2: CROSS-DATASOURCE & LOGICAL KEY MAPPINGS */}
          <Tabs.Panel value="mappings">
            <LogicalMappingsSection
              workspace={workspace}
              tables={schema.tables}
              mappings={mappings}
              suggestedCrossMappings={suggestedCrossMappings}
              canEdit={canEdit}
              onRefresh={onRefresh}
            />
          </Tabs.Panel>
        </Tabs>
      </Card>
    </Stack>
  );
}
