import { Badge, Button, Group, Paper, Stack, Table, Text, Tooltip, UnstyledButton } from '@mantine/core';
import { KeyRound, Link2, Lock, SlidersHorizontal } from 'lucide-react';
import { useEffect } from 'react';
import { useVirtualRows } from '../../hooks/useVirtualRows';
import type { ColumnDef, TableConfig, TableDef } from '../../types';
import { formatSqlType } from '../../utils/sqlTypeFormat';
import { summarizeColumnRule } from './columnRuleSummary';

const LEDGER_ROW_HEIGHT_PX = 46;
const LEDGER_CONTAINER_HEIGHT_PX = 520;
const LEDGER_VIRTUAL_THRESHOLD = 60;

export interface ColumnLedgerTableProps {
  table: TableDef;
  tableCfg: TableConfig;
  filteredColumns: ColumnDef[];
  pkColSet: Set<string>;
  fkColSet: Set<string>;
  correlatedByCol: Map<string, string>;
  editingColName: string | null;
  focusedColName: string | null;
  isWideStudio: boolean;
  canEdit: boolean;
  onInspectColumn: (colName: string) => void;
  onClearFilters: () => void;
}

export function ColumnLedgerTable({
  table,
  tableCfg,
  filteredColumns,
  pkColSet,
  fkColSet,
  correlatedByCol,
  editingColName,
  focusedColName,
  isWideStudio,
  canEdit,
  onInspectColumn,
  onClearFilters,
}: ColumnLedgerTableProps) {
  const { containerRef, virtualItems, topSpacerHeight, bottomSpacerHeight, isVirtualized, onScroll, scrollToIndex } =
    useVirtualRows<ColumnDef, HTMLElement>({
      items: filteredColumns,
      itemHeight: LEDGER_ROW_HEIGHT_PX,
      containerHeight: LEDGER_CONTAINER_HEIGHT_PX,
      overscan: 6,
      threshold: LEDGER_VIRTUAL_THRESHOLD,
    });

  const activeColName = focusedColName ?? editingColName;
  useEffect(() => {
    if (!activeColName || !isVirtualized) return;
    const idx = filteredColumns.findIndex((c) => c.name === activeColName);
    if (idx >= 0) scrollToIndex(idx);
  }, [activeColName, filteredColumns, isVirtualized, scrollToIndex]);

  if (filteredColumns.length === 0) {
    return (
      <Paper px="sm" py="md" radius="md" className="sdg-ledger-empty">
        <Stack gap={6} align="center">
          <Text size="xs" c="dimmed">
            No columns match your filter.
          </Text>
          <Button size="compact-xs" variant="default" onClick={onClearFilters}>
            Clear filters
          </Button>
        </Stack>
      </Paper>
    );
  }

  return (
    <section
      ref={containerRef}
      onScroll={onScroll}
      // biome-ignore lint/a11y/noNoninteractiveTabindex: Keyboard-scrollable overflow data region (WCAG 2.1.1)
      tabIndex={0}
      aria-label={`Columns for ${table.id.name}`}
      className="sdg-table-region sdg-ledger-frame"
      style={isVirtualized ? { maxHeight: LEDGER_CONTAINER_HEIGHT_PX, overflow: 'auto' } : undefined}
    >
      <Table highlightOnHover fz="xs" verticalSpacing="sm">
        <Table.Thead
          style={
            isVirtualized ? { position: 'sticky', top: 0, zIndex: 1, background: 'var(--sdg-surface-bg)' } : undefined
          }
        >
          <Table.Tr>
            <Table.Th>Column</Table.Th>
            <Table.Th>Type &amp; Constraints</Table.Th>
            <Table.Th>Generation Rule</Table.Th>
            <Table.Th w={96} ta="right">
              Action
            </Table.Th>
          </Table.Tr>
        </Table.Thead>
        <Table.Tbody>
          {isVirtualized && topSpacerHeight > 0 && (
            <Table.Tr aria-hidden="true" role="presentation">
              <Table.Td colSpan={4} style={{ height: topSpacerHeight, padding: 0, border: 0, lineHeight: 0 }} />
            </Table.Tr>
          )}
          {virtualItems.map(({ item: col }) => {
            const rule = tableCfg.columns?.[col.name] ?? {};
            const isPk = pkColSet.has(col.name.toUpperCase());
            const isFk = fkColSet.has(col.name.toUpperCase());
            const locked = col.systemManaged || isFk;
            const summary = summarizeColumnRule(col, rule, table, fkColSet, correlatedByCol);
            const isActiveRow = editingColName === col.name || focusedColName === col.name;
            const canInspect = !locked && canEdit;

            const nameContent = (
              <>
                {isPk ? (
                  <KeyRound size={13} color="var(--mantine-color-orange-6)" aria-hidden="true" />
                ) : isFk ? (
                  <Link2 size={13} color="var(--mantine-color-indigo-5)" aria-hidden="true" />
                ) : null}
                <Text span size="xs" fw={600}>
                  {col.name}
                </Text>
              </>
            );

            return (
              <Table.Tr key={col.name} className={isActiveRow ? 'sdg-col-row-active' : undefined}>
                <Table.Td>
                  {canInspect ? (
                    <UnstyledButton
                      type="button"
                      onClick={() => onInspectColumn(col.name)}
                      style={{
                        display: 'inline-flex',
                        alignItems: 'center',
                        gap: 6,
                        minHeight: 24,
                        textAlign: 'left',
                        width: '100%',
                      }}
                    >
                      {nameContent}
                    </UnstyledButton>
                  ) : (
                    <Group gap={6} wrap="nowrap">
                      {nameContent}
                    </Group>
                  )}
                </Table.Td>
                <Table.Td>
                  <Group gap={5} wrap="wrap">
                    <Text size="xs" ff="monospace" c="dimmed">
                      {formatSqlType(col)}
                    </Text>
                    {col.typeSpec && col.typeSpec.kind !== 'SCALAR' && (
                      <Badge size="xs" variant="light" color="indigo">
                        {col.typeSpec.kind === 'VECTOR' && col.typeSpec.vectorDimensions
                          ? `VECTOR(${col.typeSpec.vectorDimensions})`
                          : col.typeSpec.kind}
                      </Badge>
                    )}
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
                      maw={editingColName && isWideStudio ? 170 : 320}
                      title={summary.detail}
                    >
                      {summary.detail}
                    </Text>
                  </Group>
                </Table.Td>
                <Table.Td ta="right">
                  {locked ? (
                    <Tooltip
                      label={isFk ? 'Managed automatically by Foreign Key relationship' : 'System-managed column'}
                    >
                      <Badge size="xs" color="gray" variant="light" leftSection={<Lock size={10} aria-hidden="true" />}>
                        Managed
                      </Badge>
                    </Tooltip>
                  ) : canEdit ? (
                    <Button
                      size="compact-xs"
                      mih={24}
                      variant={editingColName === col.name ? 'light' : 'subtle'}
                      color="indigo"
                      leftSection={<SlidersHorizontal size={12} aria-hidden="true" />}
                      onClick={() => onInspectColumn(col.name)}
                    >
                      {editingColName === col.name ? 'Editing' : 'Edit'}
                    </Button>
                  ) : (
                    <Badge size="xs" color="gray" variant="outline" leftSection={<Lock size={10} aria-hidden="true" />}>
                      Read-only
                    </Badge>
                  )}
                </Table.Td>
              </Table.Tr>
            );
          })}
          {isVirtualized && bottomSpacerHeight > 0 && (
            <Table.Tr aria-hidden="true" role="presentation">
              <Table.Td colSpan={4} style={{ height: bottomSpacerHeight, padding: 0, border: 0, lineHeight: 0 }} />
            </Table.Tr>
          )}
        </Table.Tbody>
      </Table>
    </section>
  );
}
