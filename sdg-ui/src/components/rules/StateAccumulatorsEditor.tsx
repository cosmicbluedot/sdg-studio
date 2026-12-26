import {
  Badge,
  Button,
  Card,
  Code,
  Group,
  MultiSelect,
  NumberInput,
  Select,
  SimpleGrid,
  Stack,
  Text,
  TextInput,
} from '@mantine/core';
import { Check, Plus } from 'lucide-react';
import { useState } from 'react';
import type { LedgerAccumulatorConfig, TableConfig } from '../../types';
import { withStableKeys } from '../../utils/listKeys';
import { RuleFormHeader, RuleRowActions, type UndoDeleteNotifier, useEscapeToCancel } from './ruleAccordionShared';

export interface StateAccumulatorsEditorProps {
  tableConfig: TableConfig;
  columnOptions: string[];
  numericColumnOptions: string[];
  parentTableOptions: string[];
  drivingParentKey: string | null;
  canEdit: boolean;
  onUpdateTableConfig: (patch: Partial<TableConfig>) => void;
  onShowUndoDelete: UndoDeleteNotifier;
}

export function StateAccumulatorsEditor({
  tableConfig,
  columnOptions,
  numericColumnOptions,
  parentTableOptions,
  drivingParentKey,
  canEdit,
  onUpdateTableConfig,
  onShowUndoDelete,
}: StateAccumulatorsEditorProps) {
  const items = tableConfig.stateAccumulators ?? [];
  const [editingIdx, setEditingIdx] = useState<number | null>(null);
  const [name, setName] = useState('');
  const [parentTable, setParentTable] = useState<string | null>(drivingParentKey);
  const [partitionCols, setPartitionCols] = useState<string[]>([]);
  const [deltaCol, setDeltaCol] = useState<string | null>(numericColumnOptions[0] ?? null);
  const [beforeCol, setBeforeCol] = useState<string | null>(null);
  const [afterCol, setAfterCol] = useState<string | null>(numericColumnOptions[1] ?? null);
  const [initialBal, setInitialBal] = useState<number | string>(0);
  const [minBal, setMinBal] = useState<number | string>(0);
  const [maxBal, setMaxBal] = useState<number | string>('');
  const [scale, setScale] = useState<number | string>(2);
  const [deltaMin, setDeltaMin] = useState<number | string>('');
  const [deltaMax, setDeltaMax] = useState<number | string>('');
  const [initialExpr, setInitialExpr] = useState('');
  const [minExpr, setMinExpr] = useState('');
  const [maxExpr, setMaxExpr] = useState('');

  useEscapeToCancel(editingIdx != null, resetForm);

  function resetForm() {
    setEditingIdx(null);
    setName('');
    setParentTable(drivingParentKey);
    setPartitionCols([]);
    setDeltaCol(numericColumnOptions[0] ?? null);
    setBeforeCol(null);
    setAfterCol(numericColumnOptions[1] ?? null);
    setInitialBal(0);
    setMinBal(0);
    setMaxBal('');
    setScale(2);
    setDeltaMin('');
    setDeltaMax('');
    setInitialExpr('');
    setMinExpr('');
    setMaxExpr('');
  }

  function startEdit(idx: number) {
    const a = items[idx];
    setEditingIdx(idx);
    setName(a.name ?? '');
    setParentTable(a.parentTable ?? drivingParentKey);
    setPartitionCols(a.partitionColumns ?? []);
    setDeltaCol(a.deltaColumn);
    setBeforeCol(a.balanceBeforeColumn ?? null);
    setAfterCol(a.balanceAfterColumn);
    setInitialBal(a.initialBalance ?? 0);
    setMinBal(a.minBalance ?? 0);
    setMaxBal(a.maxBalance ?? '');
    setScale(a.scale ?? 2);
    setDeltaMin(a.deltaMin ?? '');
    setDeltaMax(a.deltaMax ?? '');
    setInitialExpr(a.initialBalanceExpression ?? '');
    setMinExpr(a.minBalanceExpression ?? '');
    setMaxExpr(a.maxBalanceExpression ?? '');
  }

  function handleSave() {
    if (!canEdit || !deltaCol || !afterCol || deltaCol === afterCol) return;
    const next: LedgerAccumulatorConfig = {
      name: name.trim() || `${afterCol} running balance`,
      parentTable: parentTable || undefined,
      partitionColumns: partitionCols.length > 0 ? partitionCols : undefined,
      deltaColumn: deltaCol,
      balanceBeforeColumn: beforeCol || undefined,
      balanceAfterColumn: afterCol,
      initialBalance: initialExpr.trim() ? undefined : initialBal === '' ? 0 : Number(initialBal),
      initialBalanceExpression: initialExpr.trim() || undefined,
      minBalance: minExpr.trim() ? undefined : minBal === '' ? undefined : Number(minBal),
      minBalanceExpression: minExpr.trim() || undefined,
      maxBalance: maxExpr.trim() ? undefined : maxBal === '' ? undefined : Number(maxBal),
      maxBalanceExpression: maxExpr.trim() || undefined,
      scale: scale === '' ? undefined : Math.max(0, Number(scale)),
      deltaMin: deltaMin === '' ? undefined : Number(deltaMin),
      deltaMax: deltaMax === '' ? undefined : Number(deltaMax),
    };
    const updated = editingIdx != null ? items.map((item, i) => (i === editingIdx ? next : item)) : [...items, next];
    onUpdateTableConfig({ stateAccumulators: updated });
    resetForm();
  }

  return (
    <Stack gap="xs">
      <Text size="xs" c="dimmed">
        Maintain an exact running ledger balance per parent or partition key: guarantees{' '}
        <Code>balance_after = balance_before + delta</Code> and stays inside <Code>[minBalance, maxBalance]</Code>.
      </Text>

      {withStableKeys(items, (a) => `${a.name ?? ''}|${a.deltaColumn}|${a.balanceAfterColumn}`).map(
        ({ item: a, key, index: i }) => (
          <Group
            key={key}
            justify="space-between"
            p={8}
            bg={editingIdx === i ? 'var(--mantine-color-teal-light)' : undefined}
            style={{ border: '1px solid var(--sdg-border)', borderRadius: 6 }}
          >
            <Group gap="xs" wrap="wrap">
              <Badge size="xs" color="teal" variant="light">
                RunningBalance
              </Badge>
              <Text size="xs" fw={600}>
                {a.name || `${a.balanceAfterColumn} ledger`}
              </Text>
              <Code>
                {a.balanceBeforeColumn ? `${a.balanceBeforeColumn} + ` : ''}
                {a.deltaColumn} → {a.balanceAfterColumn} [{a.minBalanceExpression || (a.minBalance ?? 0)} ..{' '}
                {a.maxBalanceExpression || (a.maxBalance ?? '∞')}]
              </Code>
            </Group>
            {canEdit && (
              <RuleRowActions
                editLabel="Edit accumulator"
                deleteLabel="Delete accumulator"
                editColor="teal"
                onEdit={() => startEdit(i)}
                onDelete={() => {
                  const prev = items;
                  onUpdateTableConfig({ stateAccumulators: items.filter((_, idx) => idx !== i) });
                  if (editingIdx === i) resetForm();
                  onShowUndoDelete(`Removed "${a.name || 'Running Balance'}"`, { stateAccumulators: prev });
                }}
              />
            )}
          </Group>
        )
      )}

      {canEdit && (
        <Card withBorder p="xs" radius="sm">
          <Stack gap="xs">
            {editingIdx != null && (
              <RuleFormHeader
                title={`Editing Running Balance #${editingIdx + 1}`}
                color="teal"
                isEditing
                onCancel={resetForm}
              />
            )}
            <SimpleGrid cols={{ base: 1, sm: 3 }} spacing="xs">
              <TextInput
                size="xs"
                label="Rule Name"
                placeholder="Account running balance"
                value={name}
                onChange={(e) => setName(e.currentTarget.value)}
              />
              <Select
                size="xs"
                label="Parent Table (opt)"
                clearable
                data={parentTableOptions}
                value={parentTable}
                onChange={setParentTable}
              />
              <MultiSelect
                size="xs"
                label="Partition Columns (opt)"
                placeholder="Blank = per driving parent"
                data={columnOptions}
                value={partitionCols}
                onChange={setPartitionCols}
              />
            </SimpleGrid>
            <SimpleGrid cols={{ base: 1, sm: 3 }} spacing="xs">
              <Select
                size="xs"
                label="Delta / Amount Column"
                data={numericColumnOptions}
                value={deltaCol}
                onChange={setDeltaCol}
              />
              <Select
                size="xs"
                label="Balance Before Column (opt)"
                clearable
                data={numericColumnOptions}
                value={beforeCol}
                onChange={setBeforeCol}
              />
              <Select
                size="xs"
                label="Balance After Column"
                data={numericColumnOptions}
                value={afterCol}
                onChange={setAfterCol}
              />
            </SimpleGrid>
            <SimpleGrid cols={{ base: 1, sm: 6 }} spacing="xs">
              <NumberInput
                size="xs"
                label="Initial Balance"
                value={initialBal}
                onChange={setInitialBal}
                disabled={Boolean(initialExpr.trim())}
              />
              <NumberInput
                size="xs"
                label="Min Balance"
                value={minBal}
                onChange={setMinBal}
                disabled={Boolean(minExpr.trim())}
              />
              <NumberInput
                size="xs"
                label="Max Balance (opt)"
                placeholder="∞"
                value={maxBal}
                onChange={setMaxBal}
                disabled={Boolean(maxExpr.trim())}
              />
              <NumberInput size="xs" label="Scale" min={0} max={8} value={scale} onChange={setScale} />
              <NumberInput size="xs" label="Delta Min (opt)" value={deltaMin} onChange={setDeltaMin} />
              <NumberInput size="xs" label="Delta Max (opt)" value={deltaMax} onChange={setDeltaMax} />
            </SimpleGrid>
            <SimpleGrid cols={{ base: 1, sm: 3 }} spacing="xs">
              <TextInput
                size="xs"
                label="Initial Balance Expression (opt)"
                placeholder="#parent['opening_balance']"
                ff="monospace"
                value={initialExpr}
                onChange={(e) => setInitialExpr(e.currentTarget.value)}
              />
              <TextInput
                size="xs"
                label="Min Balance Expression (opt)"
                placeholder="#parent['overdraft_floor']"
                ff="monospace"
                value={minExpr}
                onChange={(e) => setMinExpr(e.currentTarget.value)}
              />
              <TextInput
                size="xs"
                label="Max Balance Expression (opt)"
                placeholder="#parent['credit_limit']"
                ff="monospace"
                value={maxExpr}
                onChange={(e) => setMaxExpr(e.currentTarget.value)}
              />
            </SimpleGrid>
            <Group justify="flex-end">
              <Button
                size="xs"
                color="teal"
                leftSection={editingIdx != null ? <Check size={13} /> : <Plus size={13} />}
                disabled={!deltaCol || !afterCol || deltaCol === afterCol}
                onClick={handleSave}
              >
                {editingIdx != null ? 'Update Balance Rule' : 'Add Balance Rule'}
              </Button>
            </Group>
          </Stack>
        </Card>
      )}
    </Stack>
  );
}
