import { useMemo } from 'react';
import {
  Alert,
  Badge,
  Button,
  Divider,
  Group,
  Paper,
  SegmentedControl,
  Select,
  SimpleGrid,
  Stack,
  Table,
  Text,
  TextInput,
} from '@mantine/core';
import { Columns3, Database, LayoutGrid, List, Search, ShieldCheck, Table2 } from 'lucide-react';
import {
  formatSqlTableName,
  formatTableId,
  type DataSourceConfig,
  type ProjectConfig,
  type ProjectScopeFilter,
  type ResolvedProjectScope,
  type TableDef,
} from '../../types';
import type { BusinessRuleSectionId } from '../BusinessRulesPanel';
import {
  dataSourceColor,
  getTableRowSummary,
  getTableRuleBadges,
  type TableRoleFilter,
  type TableViewMode,
} from './sourceHelpers';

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
              <LayoutGrid size={12} />
              <span>Cards</span>
            </Group>
          ),
        },
        {
          value: 'list',
          label: (
            <Group gap={4} wrap="nowrap">
              <List size={12} />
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
  config: ProjectConfig;
  projectScope: ResolvedProjectScope;
  tablesWithRulesCount: number;
  tableSearch: string;
  onTableSearchChange: (value: string) => void;
  dsFilter: string;
  onDsFilterChange: (value: string) => void;
  scopeFilter: ProjectScopeFilter;
  onScopeFilterChange: (value: ProjectScopeFilter) => void;
  roleFilter: TableRoleFilter;
  onRoleFilterChange: (value: TableRoleFilter) => void;
  viewMode: TableViewMode;
  onSelectTable: (tableKey: string, focusSection?: BusinessRuleSectionId) => void;
}

export function TableExplorerSection({
  totalTableCount,
  filteredTables,
  dataSources,
  config,
  projectScope,
  tablesWithRulesCount,
  tableSearch,
  onTableSearchChange,
  dsFilter,
  onDsFilterChange,
  scopeFilter,
  onScopeFilterChange,
  roleFilter,
  onRoleFilterChange,
  viewMode,
  onSelectTable,
}: TableExplorerSectionProps) {
  const dsIndexById = useMemo(() => {
    const map = new Map<string, number>();
    dataSources.forEach((d, i) => map.set(d.id, i));
    return map;
  }, [dataSources]);

  return (
    <Stack gap="md">
      {totalTableCount === 0 ? (
        <Alert variant="light" color="indigo" icon={<Database size={16} />} title="No tables loaded yet">
          <Text size="xs">
            Upload a SQL DDL file or connect a live database using the Data Source card above to populate your schema
            tables.
          </Text>
        </Alert>
      ) : (
        <>
          {/* Filter & Search Toolbar */}
          <Group justify="space-between" wrap="wrap" gap="xs">
            <Group gap="xs" wrap="wrap" style={{ flex: 1, minWidth: 240 }}>
              <TextInput
                size="xs"
                w={260}
                placeholder="Search tables, schemas, or rules..."
                leftSection={<Search size={13} />}
                value={tableSearch}
                onChange={(e) => onTableSearchChange(e.currentTarget.value)}
              />
              {dataSources.length > 1 && (
                <Select
                  size="xs"
                  w={170}
                  value={dsFilter}
                  onChange={(v) => onDsFilterChange(v ?? 'ALL')}
                  data={[
                    { value: 'ALL', label: `All DBs (${dataSources.length})` },
                    ...dataSources.map((d) => ({ value: d.id, label: d.id })),
                  ]}
                />
              )}
              {projectScope.hasScope && (
                <SegmentedControl
                  size="xs"
                  value={scopeFilter}
                  onChange={(v) => onScopeFilterChange(v as ProjectScopeFilter)}
                  data={[
                    { label: `Scope (${projectScope.coreIds.size})`, value: 'project' },
                    { label: `+FK (${projectScope.corePlusFkIds.size})`, value: 'with_fk' },
                    { label: `All (${totalTableCount})`, value: 'all' },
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
                { label: `With Rules (${tablesWithRulesCount})`, value: 'rules' },
                { label: 'Root Tables', value: 'roots' },
                { label: 'Child Tables', value: 'children' },
              ]}
            />
          </Group>

          {filteredTables.length === 0 ? (
            <Text size="xs" c="dimmed" ta="center" py="lg">
              No tables match the current filter. Try clearing the search box or switching filters.
            </Text>
          ) : viewMode === 'cards' ? (
            /* MODERN CARDS GRID VIEW */
            <SimpleGrid cols={{ base: 1, sm: 2, lg: 3 }} spacing="sm">
              {filteredTables.map((t) => {
                const fq = formatTableId(t.id);
                const dsIdx = t.id.dataSource ? (dsIndexById.get(t.id.dataSource) ?? 0) : 0;
                const accent = dataSourceColor(dsIdx);
                const ruleBadges = getTableRuleBadges(t, config);
                const rowSummary = getTableRowSummary(t, config);
                const extFks = t.foreignKeys.filter((fk) => formatTableId(fk.targetTable) !== fq);
                const tc =
                  config.tables?.[fq] ?? config.tables?.[formatSqlTableName(t.id)] ?? config.tables?.[t.id.name];
                const rollupCount = tc?.rollups?.length ?? 0;
                const isFkRef = projectScope.hasScope && projectScope.fkDepIds.has(fq);

                return (
                  <Paper
                    key={fq}
                    withBorder
                    p="sm"
                    radius="md"
                    style={{
                      cursor: 'pointer',
                      display: 'flex',
                      flexDirection: 'column',
                      justifyContent: 'space-between',
                      transition: 'border-color 120ms ease, box-shadow 120ms ease',
                    }}
                    onClick={() => onSelectTable(fq)}
                    onMouseEnter={(e) => {
                      e.currentTarget.style.borderColor = `var(--mantine-color-${accent}-5)`;
                      e.currentTarget.style.boxShadow = 'var(--mantine-shadow-xs)';
                    }}
                    onMouseLeave={(e) => {
                      e.currentTarget.style.borderColor = '';
                      e.currentTarget.style.boxShadow = '';
                    }}
                  >
                    <Stack gap={8}>
                      <Group justify="space-between" align="flex-start" wrap="nowrap" gap="xs">
                        <div style={{ minWidth: 0 }}>
                          <Group gap={6} wrap="nowrap">
                            <Table2 size={14} color={`var(--mantine-color-${accent}-6)`} style={{ flexShrink: 0 }} />
                            <Text fw={700} size="sm" truncate>
                              {t.id.name}
                            </Text>
                          </Group>
                          <Group gap={5} mt={2} wrap="wrap">
                            {t.id.schema && (
                              <Text size="11px" c="dimmed" ff="monospace">
                                {t.id.schema}
                              </Text>
                            )}
                            {dataSources.length > 1 && t.id.dataSource && (
                              <Badge size="xs" variant="dot" color={accent}>
                                {t.id.dataSource}
                              </Badge>
                            )}
                            {isFkRef && (
                              <Badge size="xs" variant="light" color="teal">
                                FK Ref
                              </Badge>
                            )}
                          </Group>
                        </div>
                        <Badge
                          size="xs"
                          variant="light"
                          color={rowSummary.muted ? 'gray' : accent}
                          style={{ flexShrink: 0 }}
                        >
                          {rowSummary.text}
                        </Badge>
                      </Group>

                      {/* Structure metadata */}
                      <Group gap={10} wrap="wrap">
                        <Text size="11px" c="dimmed">
                          <strong>{t.columns.length}</strong> cols
                        </Text>
                        <Text size="11px" c="dimmed">
                          {extFks.length === 0 ? (
                            'Root table'
                          ) : (
                            <>
                              <strong>{extFks.length}</strong> parent FK{extFks.length === 1 ? '' : 's'}
                            </>
                          )}
                        </Text>
                        {rollupCount > 0 && (
                          <Text size="11px" c="dimmed">
                            <strong>{rollupCount}</strong> rollup{rollupCount === 1 ? '' : 's'}
                          </Text>
                        )}
                      </Group>

                      {/* Active Business Rule Badges */}
                      {ruleBadges.length > 0 ? (
                        <Group gap={4} wrap="wrap">
                          {ruleBadges.map((b) => (
                            <Badge
                              key={b.section}
                              size="xs"
                              variant="light"
                              color={b.color}
                              style={{ cursor: 'pointer' }}
                              onClick={(e) => {
                                e.stopPropagation();
                                onSelectTable(fq, b.section);
                              }}
                            >
                              {b.label}
                            </Badge>
                          ))}
                        </Group>
                      ) : (
                        <Text size="11px" c="dimmed" fs="italic">
                          Standard column generation
                        </Text>
                      )}
                    </Stack>

                    <div>
                      <Divider my={8} />
                      <Group justify="space-between" gap="xs">
                        <Button
                          size="compact-xs"
                          variant="subtle"
                          color="gray"
                          leftSection={<Columns3 size={12} />}
                          onClick={(e) => {
                            e.stopPropagation();
                            onSelectTable(fq);
                          }}
                        >
                          Columns
                        </Button>
                        <Button
                          size="compact-xs"
                          variant={ruleBadges.length > 0 ? 'light' : 'subtle'}
                          color="indigo"
                          leftSection={<ShieldCheck size={12} />}
                          onClick={(e) => {
                            e.stopPropagation();
                            onSelectTable(fq, ruleBadges[0]?.section ?? (extFks.length > 0 ? 'cardinality' : 'unique'));
                          }}
                        >
                          Business Rules{ruleBadges.length > 0 ? ` (${ruleBadges.length})` : ''}
                        </Button>
                      </Group>
                    </div>
                  </Paper>
                );
              })}
            </SimpleGrid>
          ) : (
            /* COMPACT TABLE LIST VIEW (Great for 50–1,000+ table schemas) */
            <Table striped highlightOnHover withTableBorder fz="xs">
              <Table.Thead>
                <Table.Tr>
                  <Table.Th>Table</Table.Th>
                  {dataSources.length > 1 && <Table.Th>Data Source</Table.Th>}
                  <Table.Th>Structure</Table.Th>
                  <Table.Th>Rows / Mode</Table.Th>
                  <Table.Th>Active Business Rules</Table.Th>
                  <Table.Th w={190} ta="right">
                    Configure
                  </Table.Th>
                </Table.Tr>
              </Table.Thead>
              <Table.Tbody>
                {filteredTables.map((t) => {
                  const fq = formatTableId(t.id);
                  const dsIdx = t.id.dataSource ? (dsIndexById.get(t.id.dataSource) ?? 0) : 0;
                  const accent = dataSourceColor(dsIdx);
                  const ruleBadges = getTableRuleBadges(t, config);
                  const rowSummary = getTableRowSummary(t, config);
                  const extFks = t.foreignKeys.filter((fk) => formatTableId(fk.targetTable) !== fq);
                  return (
                    <Table.Tr key={fq} style={{ cursor: 'pointer' }} onClick={() => onSelectTable(fq)}>
                      <Table.Td>
                        <Text size="xs" fw={600}>
                          {t.id.name}
                        </Text>
                        {t.id.schema && (
                          <Text size="10px" c="dimmed" ff="monospace">
                            {t.id.schema}
                          </Text>
                        )}
                      </Table.Td>
                      {dataSources.length > 1 && (
                        <Table.Td>
                          <Badge size="xs" variant="dot" color={accent}>
                            {t.id.dataSource}
                          </Badge>
                        </Table.Td>
                      )}
                      <Table.Td c="dimmed">
                        {t.columns.length} cols · {extFks.length === 0 ? 'Root' : `${extFks.length} FK`}
                      </Table.Td>
                      <Table.Td>
                        <Badge size="xs" variant="light" color={rowSummary.muted ? 'gray' : accent}>
                          {rowSummary.text}
                        </Badge>
                      </Table.Td>
                      <Table.Td>
                        {ruleBadges.length > 0 ? (
                          <Group gap={4} wrap="wrap">
                            {ruleBadges.map((b) => (
                              <Badge
                                key={b.section}
                                size="xs"
                                variant="light"
                                color={b.color}
                                onClick={(e) => {
                                  e.stopPropagation();
                                  onSelectTable(fq, b.section);
                                }}
                              >
                                {b.label}
                              </Badge>
                            ))}
                          </Group>
                        ) : (
                          <Text size="11px" c="dimmed">
                            —
                          </Text>
                        )}
                      </Table.Td>
                      <Table.Td ta="right">
                        <Group gap={4} justify="flex-end" wrap="nowrap">
                          <Button
                            size="compact-xs"
                            variant="subtle"
                            color="gray"
                            onClick={(e) => {
                              e.stopPropagation();
                              onSelectTable(fq);
                            }}
                          >
                            Columns
                          </Button>
                          <Button
                            size="compact-xs"
                            variant="light"
                            color="indigo"
                            onClick={(e) => {
                              e.stopPropagation();
                              onSelectTable(
                                fq,
                                ruleBadges[0]?.section ?? (extFks.length > 0 ? 'cardinality' : 'unique')
                              );
                            }}
                          >
                            Rules
                          </Button>
                        </Group>
                      </Table.Td>
                    </Table.Tr>
                  );
                })}
              </Table.Tbody>
            </Table>
          )}
        </>
      )}
    </Stack>
  );
}
