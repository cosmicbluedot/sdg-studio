import { Badge, Button, Group, Table, Text, TextInput } from '@mantine/core';
import { Search } from 'lucide-react';
import { useMemo, useState } from 'react';
import { useVirtualRows } from '../../hooks/useVirtualRows';
import { formatTableId, type ProjectConfig, type TableDef } from '../../types';
import type { BusinessRuleSectionId } from '../BusinessRulesPanel';
import { StudioLedgerTable } from '../ui';
import { type EdgeMeta, resolveTableConfig, summarizeEdgeCardinality } from './erLayoutAndExport';

export interface ErRelationshipsTableProps {
  tables: TableDef[];
  config: ProjectConfig;
  visibleTableIdSet: ReadonlySet<string>;
  onInspectEdge: (meta: EdgeMeta) => void;
  onSelectTable: (tableKey: string, focusSection?: BusinessRuleSectionId, focusColumn?: string) => void;
}

export function buildVisibleEdgeMetas(
  tables: TableDef[],
  config: ProjectConfig,
  visibleTableIdSet: ReadonlySet<string>
): EdgeMeta[] {
  const metas: EdgeMeta[] = [];
  for (const t of tables) {
    const childFq = formatTableId(t.id);
    if (!visibleTableIdSet.has(childFq)) continue;
    const childCfg = resolveTableConfig(t, config);
    const skewLabel = childCfg?.fkDistribution === 'ZIPF' ? '80/20 Skew (Zipf)' : 'Uniform';
    for (const fk of t.foreignKeys) {
      const parentFq = formatTableId(fk.targetTable);
      if (!visibleTableIdSet.has(parentFq)) continue;
      const crossSource = fk.sourceTable.dataSource !== fk.targetTable.dataSource || fk.logical;
      const isSelf = parentFq === childFq;
      const cardinalityLabel = summarizeEdgeCardinality(t, childCfg, fk, isSelf);
      const columnPairLabel =
        fk.targetColumns.join(', ') === fk.sourceColumns.join(', ')
          ? `${fk.sourceColumns.join(', ')}${crossSource ? ' (mapped)' : ''}`
          : `${fk.targetColumns.join(', ')} → ${fk.sourceColumns.join(', ')}${crossSource ? ' (mapped)' : ''}`;
      metas.push({
        parentCol: fk.targetColumns[0],
        childCol: fk.sourceColumns[0],
        fkName: fk.name,
        parentTable: parentFq,
        childTable: childFq,
        parentCols: fk.targetColumns,
        childCols: fk.sourceColumns,
        crossSource,
        isSelf,
        cardinalityLabel,
        columnPairLabel,
        skewLabel,
      });
    }
  }
  return metas;
}

export function ErRelationshipsTable({
  tables,
  config,
  visibleTableIdSet,
  onInspectEdge,
  onSelectTable,
}: ErRelationshipsTableProps) {
  const [search, setSearch] = useState('');

  const allEdges = useMemo(
    () => buildVisibleEdgeMetas(tables, config, visibleTableIdSet),
    [tables, config, visibleTableIdSet]
  );

  const filteredEdges = useMemo(() => {
    const q = search.trim().toLowerCase();
    if (!q) return allEdges;
    return allEdges.filter(
      (e) =>
        e.parentTable.toLowerCase().includes(q) ||
        e.childTable.toLowerCase().includes(q) ||
        e.fkName.toLowerCase().includes(q) ||
        e.columnPairLabel.toLowerCase().includes(q)
    );
  }, [allEdges, search]);

  const { containerRef, virtualItems, topSpacerHeight, bottomSpacerHeight, isVirtualized, onScroll } = useVirtualRows<
    EdgeMeta,
    HTMLDivElement
  >({
    items: filteredEdges,
    itemHeight: 42,
    containerHeight: 480,
    overscan: 6,
    threshold: 50,
  });

  return (
    <StudioLedgerTable
      ariaLabel="Entity-Relationship foreign key relationships"
      isEmpty={filteredEdges.length === 0}
      toolbar={
        <Group justify="space-between" wrap="wrap" gap="xs">
          <TextInput
            size="xs"
            w={280}
            aria-label="Filter relationships"
            placeholder="Filter by parent, child, column, or FK..."
            leftSection={<Search size={13} aria-hidden="true" />}
            value={search}
            onChange={(e) => setSearch(e.currentTarget.value)}
          />
          <Text size="xs" c="dimmed" className="sdg-num">
            {filteredEdges.length} relationship{filteredEdges.length === 1 ? '' : 's'}
          </Text>
        </Group>
      }
      emptyContent={
        <Text size="xs" c="dimmed" ta="center" py="sm">
          {allEdges.length === 0
            ? 'No foreign key relationships in the current scope.'
            : 'No relationships match your filter.'}
        </Text>
      }
    >
      <div
        ref={containerRef}
        onScroll={onScroll}
        style={isVirtualized ? { maxHeight: 480, overflow: 'auto' } : undefined}
      >
        <Table highlightOnHover fz="xs" striped>
          <Table.Thead
            style={
              isVirtualized ? { position: 'sticky', top: 0, zIndex: 1, background: 'var(--sdg-surface-bg)' } : undefined
            }
          >
            <Table.Tr>
              <Table.Th>Parent</Table.Th>
              <Table.Th>Child</Table.Th>
              <Table.Th>Kind</Table.Th>
              <Table.Th>Cardinality / Skew</Table.Th>
              <Table.Th ta="right">Actions</Table.Th>
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {isVirtualized && topSpacerHeight > 0 && (
              <Table.Tr aria-hidden="true" role="presentation">
                <Table.Td colSpan={5} style={{ height: topSpacerHeight, padding: 0, border: 0, lineHeight: 0 }} />
              </Table.Tr>
            )}
            {virtualItems.map(({ item: edge }) => (
              <Table.Tr key={`${edge.childTable}->${edge.parentTable}:${edge.fkName}`}>
                <Table.Td ff="monospace">
                  <Text size="xs" fw={600}>
                    {edge.parentTable}
                  </Text>
                  <Text size="11px" c="dimmed">
                    {edge.parentCols.join(', ')}
                  </Text>
                </Table.Td>
                <Table.Td ff="monospace">
                  <Text size="xs" fw={600}>
                    {edge.childTable}
                  </Text>
                  <Text size="11px" c="dimmed">
                    {edge.childCols.join(', ')}
                  </Text>
                </Table.Td>
                <Table.Td>
                  <Badge
                    size="xs"
                    variant="light"
                    color={edge.crossSource ? 'teal' : edge.isSelf ? 'orange' : 'indigo'}
                  >
                    {edge.crossSource ? 'Logical / Cross-DB' : edge.isSelf ? 'Self-Ref' : 'SQL FK'}
                  </Badge>
                </Table.Td>
                <Table.Td>
                  <Text size="xs" ff="monospace">
                    {edge.cardinalityLabel} · {edge.skewLabel}
                  </Text>
                </Table.Td>
                <Table.Td ta="right">
                  <Group gap={6} justify="flex-end" wrap="nowrap">
                    <Button size="compact-xs" mih={24} variant="default" onClick={() => onInspectEdge(edge)}>
                      Inspect
                    </Button>
                    <Button
                      size="compact-xs"
                      mih={24}
                      variant="light"
                      color="indigo"
                      onClick={() => onSelectTable(edge.childTable, edge.isSelf ? 'hierarchy' : 'cardinality')}
                    >
                      Tune
                    </Button>
                  </Group>
                </Table.Td>
              </Table.Tr>
            ))}
            {isVirtualized && bottomSpacerHeight > 0 && (
              <Table.Tr aria-hidden="true" role="presentation">
                <Table.Td colSpan={5} style={{ height: bottomSpacerHeight, padding: 0, border: 0, lineHeight: 0 }} />
              </Table.Tr>
            )}
          </Table.Tbody>
        </Table>
      </div>
    </StudioLedgerTable>
  );
}
