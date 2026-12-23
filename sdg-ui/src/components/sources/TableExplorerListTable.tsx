import { Badge, Button, Checkbox, Group, Table, Text, Tooltip } from '@mantine/core';
import { Check, Plus } from 'lucide-react';
import {
  formatTableId,
  type DataSourceConfig,
  type ProjectConfig,
  type ResolvedProjectScope,
  type TableDef,
} from '../../types';
import type { BusinessRuleSectionId } from '../BusinessRulesPanel';
import { dataSourceColor, getTableRowSummary, getTableRuleBadges } from './sourceHelpers';

export interface TableExplorerListTableProps {
  tables: TableDef[];
  dataSources: DataSourceConfig[];
  dsIndexById: Map<string, number>;
  config: ProjectConfig;
  projectScope: ResolvedProjectScope;
  canEdit: boolean;
  checkedIds: Set<string>;
  onToggleCheck: (tableKey: string) => void;
  onTogglePageChecks: (checked: boolean) => void;
  onSelectTable: (tableKey: string, focusSection?: BusinessRuleSectionId) => void;
  onToggleTableScope?: (tableKey: string) => void;
}

export function TableExplorerListTable({
  tables,
  dataSources,
  dsIndexById,
  config,
  projectScope,
  canEdit,
  checkedIds,
  onToggleCheck,
  onTogglePageChecks,
  onSelectTable,
  onToggleTableScope,
}: TableExplorerListTableProps) {
  const showBulkChecks = canEdit && Boolean(onToggleTableScope);
  const allPageChecked = tables.length > 0 && tables.every((t) => checkedIds.has(formatTableId(t.id)));
  const somePageChecked = !allPageChecked && tables.some((t) => checkedIds.has(formatTableId(t.id)));

  return (
    <section
      // biome-ignore lint/a11y/noNoninteractiveTabindex: Keyboard-scrollable overflow data region (WCAG 2.1.1)
      tabIndex={0}
      aria-label="Schema tables list"
      className="sdg-table-region"
    >
      <Table striped highlightOnHover fz="xs" className="sdg-fixed-table">
        <Table.Thead>
          <Table.Tr>
            {showBulkChecks && (
              <Table.Th scope="col" w={38} px="xs">
                <Checkbox
                  size="xs"
                  aria-label="Select all tables on this page"
                  checked={allPageChecked}
                  indeterminate={somePageChecked}
                  onChange={(e) => onTogglePageChecks(e.currentTarget.checked)}
                />
              </Table.Th>
            )}
            <Table.Th scope="col" w={dataSources.length > 1 ? '22%' : '26%'}>
              Table
            </Table.Th>
            {dataSources.length > 1 && (
              <Table.Th scope="col" w={110}>
                Data Source
              </Table.Th>
            )}
            {projectScope.hasScope && (
              <Table.Th scope="col" w={118}>
                Scope
              </Table.Th>
            )}
            <Table.Th scope="col" w={118}>
              Structure
            </Table.Th>
            <Table.Th scope="col" w={118}>
              Rows / Mode
            </Table.Th>
            <Table.Th scope="col">Active Business Rules</Table.Th>
            <Table.Th scope="col" w={showBulkChecks ? 245 : 145} ta="right">
              Actions
            </Table.Th>
          </Table.Tr>
        </Table.Thead>
        <Table.Tbody>
          {tables.map((t) => {
            const fq = formatTableId(t.id);
            const dsIdx = t.id.dataSource ? (dsIndexById.get(t.id.dataSource) ?? 0) : 0;
            const accent = dataSourceColor(dsIdx);
            const ruleBadges = getTableRuleBadges(t, config);
            const rowSummary = getTableRowSummary(t, config);
            const extFks = t.foreignKeys.filter((fk) => formatTableId(fk.targetTable) !== fq);
            const inCoreScope = projectScope.hasScope && projectScope.coreIds.has(fq);
            const isFkRef = projectScope.hasScope && !inCoreScope && projectScope.fkDepIds.has(fq);
            const isChecked = checkedIds.has(fq);

            return (
              <Table.Tr key={fq} style={{ cursor: 'pointer' }} onClick={() => onSelectTable(fq)}>
                {showBulkChecks && (
                  <Table.Td px="xs" onClick={(e) => e.stopPropagation()}>
                    <Checkbox
                      size="xs"
                      aria-label={`Select ${fq}`}
                      checked={isChecked}
                      onChange={() => onToggleCheck(fq)}
                    />
                  </Table.Td>
                )}
                <Table.Td>
                  <Tooltip label={fq} openDelay={300}>
                    <div className="sdg-cell-ellipsis">
                      <Text span size="xs" fw={600}>
                        {t.id.name}
                      </Text>
                      {t.id.schema && (
                        <Text span size="10px" c="dimmed" ff="monospace" ml={6}>
                          {t.id.schema}
                        </Text>
                      )}
                    </div>
                  </Tooltip>
                </Table.Td>
                {dataSources.length > 1 && (
                  <Table.Td>
                    <Badge size="xs" variant="dot" color={accent}>
                      {t.id.dataSource}
                    </Badge>
                  </Table.Td>
                )}
                {projectScope.hasScope && (
                  <Table.Td>
                    {inCoreScope ? (
                      <Badge size="xs" variant="filled" color="indigo">
                        In Scope
                      </Badge>
                    ) : isFkRef ? (
                      <Badge size="xs" variant="light" color="teal">
                        Auto FK
                      </Badge>
                    ) : (
                      <Text size="11px" c="dimmed">
                        Not in scope
                      </Text>
                    )}
                  </Table.Td>
                )}
                <Table.Td c="dimmed">
                  <span className="sdg-cell-ellipsis">
                    {t.columns.length} cols · {extFks.length === 0 ? 'Root' : `${extFks.length} FK`}
                  </span>
                </Table.Td>
                <Table.Td>
                  <Badge size="xs" variant="light" color={rowSummary.muted ? 'gray' : accent}>
                    {rowSummary.text}
                  </Badge>
                </Table.Td>
                <Table.Td>
                  {ruleBadges.length > 0 ? (
                    <Group gap={4} wrap="nowrap" style={{ overflow: 'hidden' }}>
                      {ruleBadges.slice(0, 2).map((b) => (
                        <Badge
                          key={b.section}
                          size="xs"
                          variant="light"
                          color={b.color}
                          style={{ cursor: 'pointer', flexShrink: 0 }}
                          onClick={(e) => {
                            e.stopPropagation();
                            onSelectTable(fq, b.section);
                          }}
                        >
                          {b.label}
                        </Badge>
                      ))}
                      {ruleBadges.length > 2 && (
                        <Badge size="xs" variant="outline" color="gray" style={{ flexShrink: 0 }}>
                          +{ruleBadges.length - 2}
                        </Badge>
                      )}
                    </Group>
                  ) : (
                    <Text size="11px" c="dimmed">
                      —
                    </Text>
                  )}
                </Table.Td>
                <Table.Td ta="right" onClick={(e) => e.stopPropagation()}>
                  <Group gap={4} justify="flex-end" wrap="nowrap">
                    {canEdit && onToggleTableScope && (
                      <Tooltip
                        label={
                          inCoreScope
                            ? 'Remove from Project Scope'
                            : projectScope.hasScope
                              ? 'Add to Project Scope'
                              : 'Start a Project Scope shortlist with this table'
                        }
                      >
                        <Button
                          size="compact-xs"
                          variant={inCoreScope ? 'light' : 'default'}
                          color={inCoreScope ? 'indigo' : undefined}
                          aria-label={inCoreScope ? `In Scope — remove ${fq} from project scope` : `Add ${fq} to scope`}
                          leftSection={
                            inCoreScope ? <Check size={11} aria-hidden="true" /> : <Plus size={11} aria-hidden="true" />
                          }
                          onClick={() => onToggleTableScope(fq)}
                        >
                          {inCoreScope ? 'In Scope' : 'Scope'}
                        </Button>
                      </Tooltip>
                    )}
                    <Button size="compact-xs" variant="subtle" color="gray" onClick={() => onSelectTable(fq)}>
                      Columns
                    </Button>
                    <Button
                      size="compact-xs"
                      variant="light"
                      color="indigo"
                      onClick={() =>
                        onSelectTable(fq, ruleBadges[0]?.section ?? (extFks.length > 0 ? 'cardinality' : 'unique'))
                      }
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
    </section>
  );
}
