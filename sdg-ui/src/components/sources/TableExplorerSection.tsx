import {
  Alert,
  Badge,
  Button,
  Group,
  Menu,
  Paper,
  SegmentedControl,
  Select,
  Stack,
  Switch,
  Text,
  TextInput,
  Tooltip,
} from '@mantine/core';
import {
  Check,
  ChevronDown,
  Database,
  Filter,
  LayoutGrid,
  List,
  Plus,
  Search,
  SlidersHorizontal,
  X,
} from 'lucide-react';
import { useMemo } from 'react';
import {
  type DataSourceConfig,
  formatTableId,
  type ProjectConfig,
  type ResolvedProjectScope,
  type TableDef,
} from '../../types';
import type { BusinessRuleSectionId } from '../BusinessRulesPanel';
import type { TableRoleFilter, TableViewMode } from './sourceHelpers';
import { TableExplorerCardsGrid } from './TableExplorerCardsGrid';
import { TableExplorerListTable } from './TableExplorerListTable';
import { TableExplorerPaginationBar } from './TableExplorerPaginationBar';
import type { SchemaBucket } from './tableScopeMatch';

interface TableExplorerViewToggleProps {
  viewMode: TableViewMode;
  onChange: (mode: TableViewMode) => void;
}

export function TableExplorerViewToggle({ viewMode, onChange }: TableExplorerViewToggleProps) {
  return (
    <SegmentedControl
      size="xs"
      value={viewMode}
      onChange={(v) => onChange(v as TableViewMode)}
      data={[
        {
          value: 'list',
          label: (
            <Group gap={4} wrap="nowrap">
              <List size={12} aria-hidden="true" />
              <span>List</span>
            </Group>
          ),
        },
        {
          value: 'cards',
          label: (
            <Group gap={4} wrap="nowrap">
              <LayoutGrid size={12} aria-hidden="true" />
              <span>Cards</span>
            </Group>
          ),
        },
      ]}
    />
  );
}

const ROLE_LABELS: Record<TableRoleFilter, string> = {
  all: 'All tables',
  in_scope: 'Pinned in scope',
  rules: 'With rules',
  roots: 'Root tables',
  children: 'Child tables',
};

interface TableExplorerSectionProps {
  totalTableCount: number;
  filteredTables: TableDef[];
  dataSources: DataSourceConfig[];
  schemas: SchemaBucket[];
  config: ProjectConfig;
  projectScope: ResolvedProjectScope;
  scopeView?: 'scoped' | 'all';
  onScopeViewChange?: (mode: 'scoped' | 'all') => void;
  includeFkParents?: boolean;
  onIncludeFkParentsChange?: (checked: boolean) => void;
  onOpenScopeModal?: () => void;
  onClearScope?: () => void;
  canEdit: boolean;
  tablesWithRulesCount: number;
  tableSearch: string;
  onTableSearchChange: (value: string) => void;
  dsFilter: string;
  onDsFilterChange: (value: string) => void;
  schemaFilter: string;
  onSchemaFilterChange: (value: string) => void;
  roleFilter: TableRoleFilter;
  onRoleFilterChange: (value: TableRoleFilter) => void;
  viewMode: TableViewMode;
  page: number;
  pageSize: number;
  onPageChange: (nextPage: number) => void;
  onPageSizeChange: (nextSize: number) => void;
  checkedIds: Set<string>;
  onToggleCheck: (tableKey: string) => void;
  onSelectIds: (ids: string[]) => void;
  onClearChecks: () => void;
  onBulkAddScope?: (ids: string[]) => void;
  onBulkRemoveScope?: (ids: string[]) => void;
  onToggleTableScope?: (tableKey: string) => void;
  onSelectTable: (tableKey: string, focusSection?: BusinessRuleSectionId) => void;
  onOpenTableRules?: (tableKey: string, focusSection?: BusinessRuleSectionId | null) => void;
}

export function TableExplorerSection({
  totalTableCount,
  filteredTables,
  dataSources,
  schemas,
  config,
  projectScope,
  scopeView = 'all',
  onScopeViewChange,
  includeFkParents = true,
  onIncludeFkParentsChange,
  onOpenScopeModal,
  onClearScope,
  canEdit,
  tablesWithRulesCount,
  tableSearch,
  onTableSearchChange,
  dsFilter,
  onDsFilterChange,
  schemaFilter,
  onSchemaFilterChange,
  roleFilter,
  onRoleFilterChange,
  viewMode,
  page,
  pageSize,
  onPageChange,
  onPageSizeChange,
  checkedIds,
  onToggleCheck,
  onSelectIds,
  onClearChecks,
  onBulkAddScope,
  onBulkRemoveScope,
  onToggleTableScope,
  onSelectTable,
  onOpenTableRules,
}: TableExplorerSectionProps) {
  const dsIndexById = useMemo(() => {
    const map = new Map<string, number>();
    for (const [i, d] of dataSources.entries()) map.set(d.id, i);
    return map;
  }, [dataSources]);

  const totalPages = Math.max(1, Math.ceil(filteredTables.length / pageSize));
  const clampedPage = Math.min(Math.max(1, page), totalPages);
  const pageItems = useMemo(() => {
    const start = (clampedPage - 1) * pageSize;
    return filteredTables.slice(start, start + pageSize);
  }, [filteredTables, clampedPage, pageSize]);

  function handleTogglePageChecks(checked: boolean) {
    const pageKeys = pageItems.map((t) => formatTableId(t.id));
    if (checked) {
      const merged = new Set(checkedIds);
      for (const k of pageKeys) merged.add(k);
      onSelectIds(Array.from(merged));
    } else {
      const drop = new Set(pageKeys);
      onSelectIds(Array.from(checkedIds).filter((k) => !drop.has(k)));
    }
  }

  return (
    <Stack gap="sm">
      {totalTableCount === 0 ? (
        <Alert
          variant="light"
          color="indigo"
          icon={<Database size={16} aria-hidden="true" />}
          title="No tables loaded yet"
        >
          <Text size="xs">
            Upload a SQL DDL file or connect a live database using the Data Source strip above to populate your schema
            tables.
          </Text>
        </Alert>
      ) : (
        <>
          <Group justify="space-between" wrap="wrap" gap="xs">
            <Group gap="xs" wrap="wrap" style={{ flex: 1, minWidth: 260 }}>
              <TextInput
                size="xs"
                w={260}
                aria-label="Search tables by name, schema, rule, or wildcard"
                placeholder="Search tables, wildcards (ORD_*), or rules..."
                leftSection={<Search size={13} aria-hidden="true" />}
                value={tableSearch}
                onChange={(e) => onTableSearchChange(e.currentTarget.value)}
              />

              {projectScope.hasScope && onScopeViewChange ? (
                <SegmentedControl
                  size="xs"
                  aria-label="Table scope view"
                  value={scopeView}
                  onChange={(v) => onScopeViewChange(v as 'scoped' | 'all')}
                  data={[
                    {
                      value: 'scoped',
                      label: `Scoped (${projectScope.coreIds.size}${projectScope.fkDepIds.size > 0 ? ` + ${projectScope.fkDepIds.size} FK` : ''})`,
                    },
                    { value: 'all', label: `All (${totalTableCount.toLocaleString()})` },
                  ]}
                />
              ) : null}

              {schemas.length > 1 && (
                <Select
                  size="xs"
                  w={165}
                  aria-label="Filter by schema"
                  value={schemaFilter}
                  onChange={(v) => onSchemaFilterChange(v ?? 'ALL')}
                  data={[
                    { value: 'ALL', label: `All Schemas (${schemas.length})` },
                    ...schemas.map((s) => ({ value: s.schema, label: `${s.schema} (${s.count.toLocaleString()})` })),
                  ]}
                />
              )}

              {dataSources.length > 1 && (
                <Select
                  size="xs"
                  w={150}
                  aria-label="Filter by data source"
                  value={dsFilter}
                  onChange={(v) => onDsFilterChange(v ?? 'ALL')}
                  data={[
                    { value: 'ALL', label: `All DBs (${dataSources.length})` },
                    ...dataSources.map((d) => ({ value: d.id, label: d.id })),
                  ]}
                />
              )}

              <Menu position="bottom-start" shadow="md" width={210}>
                <Menu.Target>
                  <Button
                    size="xs"
                    variant={roleFilter === 'all' ? 'default' : 'light'}
                    color={roleFilter === 'all' ? undefined : 'indigo'}
                    leftSection={<Filter size={12} aria-hidden="true" />}
                    rightSection={<ChevronDown size={11} opacity={0.65} aria-hidden="true" />}
                  >
                    {roleFilter === 'all' ? 'Filter' : ROLE_LABELS[roleFilter]}
                  </Button>
                </Menu.Target>
                <Menu.Dropdown>
                  <Menu.Label>Filter Tables</Menu.Label>
                  <Menu.Item
                    rightSection={roleFilter === 'all' ? <Check size={12} aria-hidden="true" /> : null}
                    onClick={() => onRoleFilterChange('all')}
                  >
                    All tables
                  </Menu.Item>
                  {projectScope.hasScope && (
                    <Menu.Item
                      rightSection={
                        <Group gap={6} wrap="nowrap">
                          <Badge size="xs" variant="light" color="indigo">
                            {projectScope.coreIds.size}
                          </Badge>
                          {roleFilter === 'in_scope' && <Check size={12} aria-hidden="true" />}
                        </Group>
                      }
                      onClick={() => onRoleFilterChange('in_scope')}
                    >
                      Pinned in scope
                    </Menu.Item>
                  )}
                  <Menu.Item
                    rightSection={
                      <Group gap={6} wrap="nowrap">
                        <Badge size="xs" variant="light" color="teal">
                          {tablesWithRulesCount}
                        </Badge>
                        {roleFilter === 'rules' && <Check size={12} aria-hidden="true" />}
                      </Group>
                    }
                    onClick={() => onRoleFilterChange('rules')}
                  >
                    With rules
                  </Menu.Item>
                  <Menu.Item
                    rightSection={roleFilter === 'roots' ? <Check size={12} aria-hidden="true" /> : null}
                    onClick={() => onRoleFilterChange('roots')}
                  >
                    Root tables
                  </Menu.Item>
                  <Menu.Item
                    rightSection={roleFilter === 'children' ? <Check size={12} aria-hidden="true" /> : null}
                    onClick={() => onRoleFilterChange('children')}
                  >
                    Child tables
                  </Menu.Item>
                </Menu.Dropdown>
              </Menu>
            </Group>

            <Group gap="xs" wrap="wrap">
              {projectScope.hasScope &&
                scopeView === 'scoped' &&
                projectScope.fkDepIds.size > 0 &&
                onIncludeFkParentsChange && (
                  <Switch
                    size="xs"
                    label={`+${projectScope.fkDepIds.size} FK parents`}
                    checked={includeFkParents}
                    onChange={(e) => onIncludeFkParentsChange(e.currentTarget.checked)}
                  />
                )}
              {canEdit && onOpenScopeModal && totalTableCount > 1 && (
                <Tooltip label="Pick tables in bulk with wildcards or paste list">
                  <Button
                    size="xs"
                    variant="subtle"
                    color="indigo"
                    leftSection={<SlidersHorizontal size={12} aria-hidden="true" />}
                    onClick={onOpenScopeModal}
                  >
                    Bulk Scope
                  </Button>
                </Tooltip>
              )}
              {canEdit && projectScope.hasScope && onClearScope && (
                <Button
                  size="xs"
                  variant="subtle"
                  color="gray"
                  leftSection={<X size={12} aria-hidden="true" />}
                  onClick={onClearScope}
                >
                  Clear Scope
                </Button>
              )}
            </Group>
          </Group>

          {canEdit && checkedIds.size > 0 && onBulkAddScope && onBulkRemoveScope && (
            <Paper
              withBorder
              px="sm"
              py={6}
              radius="md"
              style={{
                borderColor: 'var(--mantine-color-indigo-5)',
                background: 'var(--sdg-surface-subtle)',
              }}
            >
              <Group justify="space-between" wrap="wrap" gap="xs">
                <Group gap="xs" wrap="wrap">
                  <Text size="xs" fw={700} c="indigo">
                    {checkedIds.size.toLocaleString()} selected
                  </Text>
                  {filteredTables.length > checkedIds.size && (
                    <Button
                      size="compact-xs"
                      variant="subtle"
                      onClick={() => onSelectIds(filteredTables.map((t) => formatTableId(t.id)))}
                    >
                      Select all {filteredTables.length.toLocaleString()} matching
                    </Button>
                  )}
                  <Button
                    size="compact-xs"
                    variant="subtle"
                    color="gray"
                    leftSection={<X size={11} aria-hidden="true" />}
                    onClick={onClearChecks}
                  >
                    Clear
                  </Button>
                </Group>
                <Group gap="xs" wrap="wrap">
                  <Button
                    size="compact-xs"
                    color="indigo"
                    leftSection={<Plus size={12} aria-hidden="true" />}
                    onClick={() => onBulkAddScope(Array.from(checkedIds))}
                  >
                    Add Selected to Project Scope
                  </Button>
                  {projectScope.hasScope && (
                    <Button
                      size="compact-xs"
                      variant="default"
                      leftSection={<Check size={12} aria-hidden="true" />}
                      onClick={() => onBulkRemoveScope(Array.from(checkedIds))}
                    >
                      Remove from Scope
                    </Button>
                  )}
                </Group>
              </Group>
            </Paper>
          )}

          {filteredTables.length === 0 ? (
            <Paper px="sm" py="md" radius="md" className="sdg-ledger-empty">
              <Stack gap="xs" align="center">
                {scopeView === 'scoped' &&
                projectScope.hasScope &&
                totalTableCount > projectScope.coreIds.size &&
                onScopeViewChange ? (
                  <>
                    <Text size="xs" c="dimmed" ta="center">
                      {tableSearch.trim()
                        ? `No matches for "${tableSearch.trim()}" in your Project Scope.`
                        : 'No tables in your Project Scope match the active filters.'}
                    </Text>
                    <Button
                      size="compact-xs"
                      variant="light"
                      color="indigo"
                      leftSection={<Search size={12} aria-hidden="true" />}
                      onClick={() => onScopeViewChange('all')}
                    >
                      0 matches in Project Scope — Search All ({totalTableCount.toLocaleString()}) Tables
                    </Button>
                  </>
                ) : (
                  <Text size="xs" c="dimmed" ta="center">
                    No tables match the current filter. Try clearing the search box or switching filters.
                  </Text>
                )}
              </Stack>
            </Paper>
          ) : viewMode === 'cards' ? (
            <Stack gap="sm">
              <TableExplorerCardsGrid
                tables={pageItems}
                dataSources={dataSources}
                dsIndexById={dsIndexById}
                config={config}
                projectScope={projectScope}
                canEdit={canEdit}
                onSelectTable={onSelectTable}
                onOpenTableRules={onOpenTableRules}
                onToggleTableScope={onToggleTableScope}
              />
              {filteredTables.length > pageSize && (
                <div className="sdg-ledger-frame">
                  <TableExplorerPaginationBar
                    page={clampedPage}
                    pageSize={pageSize}
                    totalItems={filteredTables.length}
                    onPageChange={onPageChange}
                    onPageSizeChange={onPageSizeChange}
                  />
                </div>
              )}
            </Stack>
          ) : (
            <div className="sdg-ledger-frame">
              <TableExplorerListTable
                tables={pageItems}
                dataSources={dataSources}
                dsIndexById={dsIndexById}
                config={config}
                projectScope={projectScope}
                canEdit={canEdit}
                checkedIds={checkedIds}
                onToggleCheck={onToggleCheck}
                onTogglePageChecks={handleTogglePageChecks}
                onSelectTable={onSelectTable}
                onOpenTableRules={onOpenTableRules}
                onToggleTableScope={onToggleTableScope}
              />
              <TableExplorerPaginationBar
                page={clampedPage}
                pageSize={pageSize}
                totalItems={filteredTables.length}
                onPageChange={onPageChange}
                onPageSizeChange={onPageSizeChange}
              />
            </div>
          )}
        </>
      )}
    </Stack>
  );
}
