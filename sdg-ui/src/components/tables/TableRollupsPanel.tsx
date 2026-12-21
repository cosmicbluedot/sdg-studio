import { useEffect, useState } from 'react';
import { Badge, Button, Group, Select, Stack, Text, TextInput } from '@mantine/core';
import { Calculator, Plus } from 'lucide-react';
import { formatSqlTableName, formatTableId, type RollupRuleConfig, type TableDef } from '../../types';
import { withStableKeys } from '../../utils/listKeys';
import { EmptyState } from '../ui/EmptyState';
import { type BaseTabProps, RuleListRow } from './tableAdvancedShared';

interface RollupsTabProps extends BaseTabProps {
  table: TableDef;
  tableKey: string;
  childTables: TableDef[];
}

export function RollupsTab({
  table,
  tableKey,
  tableCfg,
  allColNames,
  childTables,
  canEdit,
  onUpdateTableConfig,
}: RollupsTabProps) {
  const [showAddRollupForm, setShowAddRollupForm] = useState(false);
  const [newRollupTarget, setNewRollupTarget] = useState<string | null>(null);
  const [newRollupFn, setNewRollupFn] = useState<RollupRuleConfig['function']>('SUM');
  const [newRollupChild, setNewRollupChild] = useState<string | null>(null);
  const [newRollupChildCol, setNewRollupChildCol] = useState<string | null>(null);
  const [newRollupWhere, setNewRollupWhere] = useState('');
  const [newRollupOrderBy, setNewRollupOrderBy] = useState<string | null>(null);

  useEffect(() => {
    if (tableKey) setShowAddRollupForm(false);
  }, [tableKey]);

  const numericTypes = ['DECIMAL', 'DOUBLE', 'INTEGER', 'BIGINT'];
  const numericTargetCols = table.columns
    .filter((c) => !c.identity && !c.computed && !c.temporal && numericTypes.includes(c.logicalType))
    .map((c) => c.name);
  const selectedChildDef = childTables.find((t) => formatTableId(t.id) === newRollupChild) ?? null;
  const numericChildCols = (selectedChildDef?.columns ?? [])
    .filter((c) => numericTypes.includes(c.logicalType))
    .map((c) => c.name);

  function handleAddRollup() {
    if (!newRollupTarget || !newRollupChild) return;
    if (newRollupFn !== 'COUNT' && !newRollupChildCol) return;
    const next: RollupRuleConfig[] = [
      ...(tableCfg.rollups ?? []),
      {
        targetColumn: newRollupTarget,
        childTable: newRollupChild,
        childColumn: newRollupFn === 'COUNT' ? undefined : (newRollupChildCol ?? undefined),
        function: newRollupFn,
        where: newRollupWhere.trim() || undefined,
        orderByColumn: newRollupOrderBy || undefined,
      },
    ];
    onUpdateTableConfig({ rollups: next });
    setNewRollupTarget(null);
    setNewRollupChildCol(null);
    setNewRollupWhere('');
    setNewRollupOrderBy(null);
  }

  const rollups = tableCfg.rollups ?? [];
  const allowAnyCol = ['FIRST', 'LAST', 'MIN', 'MAX'].includes(newRollupFn);

  return (
    <Stack gap="sm">
      <Text size="xs" c="dimmed">
        Automatically update a parent column using <code>SUM</code>, <code>COUNT</code>, <code>MIN</code>,{' '}
        <code>MAX</code>, <code>AVG</code>, <code>FIRST</code>, or <code>LAST</code> of its child rows (with optional{' '}
        <code>WHERE</code> filter, <code>ORDER BY</code> column, and 3-level bottom-up cascading).
      </Text>
      {withStableKeys(rollups, (r) => `${r.targetColumn}|${r.function}|${r.childTable}|${r.childColumn ?? ''}`).map(
        ({ item: r, key, index: idx }) => (
          <RuleListRow
            key={key}
            canEdit={canEdit}
            onRemove={() => onUpdateTableConfig({ rollups: rollups.filter((_, i) => i !== idx) })}
          >
            <Group gap="xs" wrap="wrap">
              <Badge size="xs" color="indigo" variant="filled">
                {r.function}
              </Badge>
              <Text size="xs" ff="monospace" fw={600}>
                {r.targetColumn} = {r.function}({r.childTable}
                {r.childColumn ? `.${r.childColumn}` : '.*'}){r.where ? ` WHERE ${r.where}` : ''}
                {r.orderByColumn ? ` ORDER BY ${r.orderByColumn}` : ''}
              </Text>
            </Group>
          </RuleListRow>
        )
      )}
      {!canEdit ? (
        rollups.length === 0 && (
          <Text size="xs" c="dimmed" fs="italic">
            No parent rollups configured on this table.
          </Text>
        )
      ) : childTables.length === 0 ? (
        <EmptyState
          compact
          icon={<Calculator size={16} />}
          title="No child tables reference this table"
          description="Parent rollups aggregate values from child tables (such as summing line_total into total_amount)."
        />
      ) : rollups.length === 0 && !showAddRollupForm ? (
        <EmptyState
          compact
          icon={<Calculator size={16} />}
          title="No parent rollups configured"
          description="Automatically balance totals, counts, or FIRST/LAST child dates across up to 3 cascading tiers."
          action={
            <Button
              size="xs"
              variant="light"
              leftSection={<Plus size={13} />}
              onClick={() => setShowAddRollupForm(true)}
            >
              Add Parent Rollup
            </Button>
          }
        />
      ) : (
        <Group align="flex-end" gap="xs" wrap="wrap">
          <Select
            size="xs"
            label="Parent Column"
            placeholder="total_amount"
            w={160}
            data={allowAnyCol ? allColNames : numericTargetCols}
            value={newRollupTarget}
            onChange={setNewRollupTarget}
          />
          <Select
            size="xs"
            label="Aggregate"
            w={105}
            data={['SUM', 'COUNT', 'AVG', 'MIN', 'MAX', 'FIRST', 'LAST']}
            value={newRollupFn}
            onChange={(v) => setNewRollupFn((v as RollupRuleConfig['function']) ?? 'SUM')}
          />
          <Select
            size="xs"
            label="Child Table"
            placeholder="Select child table"
            w={200}
            data={childTables.map((t) => ({ value: formatTableId(t.id), label: formatSqlTableName(t.id) }))}
            value={newRollupChild}
            onChange={(v) => {
              setNewRollupChild(v);
              setNewRollupChildCol(null);
              setNewRollupOrderBy(null);
            }}
          />
          {newRollupFn !== 'COUNT' && (
            <Select
              size="xs"
              label="Child Column"
              placeholder="line_total"
              w={145}
              data={allowAnyCol ? (selectedChildDef?.columns.map((c) => c.name) ?? []) : numericChildCols}
              value={newRollupChildCol}
              onChange={setNewRollupChildCol}
              disabled={!selectedChildDef}
            />
          )}
          <TextInput
            size="xs"
            label="Optional WHERE (SpEL)"
            placeholder="#row['event_type'] == 'CLOSED'"
            w={210}
            value={newRollupWhere}
            onChange={(e) => setNewRollupWhere(e.currentTarget.value)}
          />
          {(newRollupFn === 'FIRST' || newRollupFn === 'LAST') && (
            <Select
              size="xs"
              label="Order By Column"
              clearable
              w={140}
              data={selectedChildDef?.columns.map((c) => c.name) ?? []}
              value={newRollupOrderBy}
              onChange={setNewRollupOrderBy}
              disabled={!selectedChildDef}
            />
          )}
          <Button
            size="xs"
            variant="light"
            leftSection={<Plus size={13} />}
            disabled={!newRollupTarget || !newRollupChild || (newRollupFn !== 'COUNT' && !newRollupChildCol)}
            onClick={handleAddRollup}
          >
            Add Rollup
          </Button>
        </Group>
      )}
    </Stack>
  );
}
