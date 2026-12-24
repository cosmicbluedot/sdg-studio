import { useMemo } from 'react';
import { Alert, Button, Group, Paper, SegmentedControl, Select, Stack, Text, TextInput } from '@mantine/core';
import { Check, Database, LayoutGrid, List, Plus, Search, X } from 'lucide-react';
import {
  formatTableId,
  type DataSourceConfig,
  type ProjectConfig,
  type ResolvedProjectScope,
  type TableDef,
} from '../../types';
import type { BusinessRuleSectionId } from '../BusinessRulesPanel';
import { TableExplorerCardsGrid } from './TableExplorerCardsGrid';
import { TableExplorerListTable } from './TableExplorerListTable';
import { TableExplorerPaginationBar } from './TableExplorerPaginationBar';
import type { TableRoleFilter, TableViewMode } from './sourceHelpers';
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
          value: 'cards',
          label: (
            <Group gap={4} wrap="nowrap">
              <LayoutGrid size={12} aria-hidden="true" />
              <span>Cards</span>
            </Group>
          ),
        },
        {
          value: 'list',
          label: (
            <Group gap={4} wrap="nowrap">
              <List size={12} aria-hidden="true" />
              <span>List</span>
            </Group>
          ),
        },
      ]}
    />
  );
}

interface TableExplorerSectionProps {
  totalTableCount: number;
  filteredTables: TableDef[];
  dataSources: DataSourceConfig[];
  schemas: SchemaBucket[];
  config: ProjectConfig;
  projectScope: ResolvedProjectScope;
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
}

export function TableExplorerSection({
  totalTableCount,
  filteredTables,
  dataSources,
  schemas,
  config,
  projectScope,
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
            Upload a SQL DDL file or connect a live database using the Data Source card above to populate your schema
            tables.
          </Text>
        </Alert>
      ) : (
        <>
          <Group justify="space-between" wrap="wrap" gap="xs">
            <Group gap="xs" wrap="wrap" style={{ flex: 1, minWidth: 240 }}>
              <TextInput
                size="xs"
                w={270}
                aria-label="Search tables by name, schema, rule, or wildcard"
                placeholder="Search tables, wildcards (ORD_*), or rules..."
                leftSection={<Search size={13} aria-hidden="true" />}
                value={tableSearch}
                onChange={(e) => onTableSearchChange(e.currentTarget.value)}
              />
              {schemas.length > 1 && (
                <Select
                  size="xs"
                  w={175}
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
                  w={165}
                  aria-label="Filter by data source"
                  value={dsFilter}
                  onChange={(v) => onDsFilterChange(v ?? 'ALL')}
                  data={[
                    { value: 'ALL', label: `All DBs (${dataSources.length})` },
                    ...dataSources.map((d) => ({ value: d.id, label: d.id })),
                  ]}
                />
              )}
            </Group>

            <SegmentedControl
              size="xs"
              value={roleFilter}
              onChange={(v) => onRoleFilterChange(v as TableRoleFilter)}
              data={[
                { label: 'All', value: 'all' },
                ...(projectScope.hasScope
                  ? [{ label: `In Scope (${projectScope.coreIds.size})`, value: 'in_scope' }]
                  : []),
                { label: `With Rules (${tablesWithRulesCount})`, value: 'rules' },
                { label: 'Root Tables', value: 'roots' },
                { label: 'Child Tables', value: 'children' },
              ]}
            />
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
            <Text size="xs" c="dimmed" ta="center" py="lg">
              No tables match the current filter. Try clearing the search box or switching filters.
            </Text>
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
                onToggleTableScope={onToggleTableScope}
              />
              {filteredTables.length > pageSize && (
                <Paper withBorder radius="md" style={{ overflow: 'hidden' }}>
                  <TableExplorerPaginationBar
                    page={clampedPage}
                    pageSize={pageSize}
                    totalItems={filteredTables.length}
                    onPageChange={onPageChange}
                    onPageSizeChange={onPageSizeChange}
                  />
                </Paper>
              )}
            </Stack>
          ) : (
            <Paper withBorder radius="md" style={{ overflow: 'hidden' }}>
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
                onToggleTableScope={onToggleTableScope}
              />
              <TableExplorerPaginationBar
                page={clampedPage}
                pageSize={pageSize}
                totalItems={filteredTables.length}
                onPageChange={onPageChange}
                onPageSizeChange={onPageSizeChange}
              />
            </Paper>
          )}
        </>
      )}
    </Stack>
  );
}
