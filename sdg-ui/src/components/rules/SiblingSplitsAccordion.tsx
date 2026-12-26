import {
  Badge,
  Button,
  Card,
  Code,
  Group,
  NumberInput,
  Select,
  SimpleGrid,
  Stack,
  Table,
  Text,
  TextInput,
} from '@mantine/core';
import { Check, Percent, Plus } from 'lucide-react';
import { useState } from 'react';
import type { BusinessInvariantConfig, SiblingSplitConfig, TableConfig } from '../../types';
import { withStableKeys } from '../../utils/listKeys';
import { formatSpelToPlainEnglish, type ParentColumnSource, VisualConditionBuilder } from '../VisualConditionBuilder';
import {
  parseAnchorParentCol,
  RuleFormHeader,
  RuleRowActions,
  RuleSectionFrame,
  type UndoDeleteNotifier,
  useEscapeToCancel,
} from './ruleAccordionShared';

const SPLIT_MODE_OPTIONS = [
  { value: 'PARTITION', label: 'Split to Exact Total (e.g. 100%)' },
  { value: 'BALANCED_PAIRS', label: 'Double-Entry Balance (Debits = Credits)' },
  { value: 'FX_BALANCED_PAIRS', label: 'Multi-Currency FX Balanced Pairs' },
];

type SplitMode = 'PARTITION' | 'BALANCED_PAIRS' | 'FX_BALANCED_PAIRS';

export interface SiblingSplitsAccordionProps {
  frameless?: boolean;
  tableKey: string;
  drivingParentKey: string | null;
  drivingParentName?: string;
  columnOptions: string[];
  numericColumnOptions: string[];
  parentNumericColumnOptions: string[];
  parentColumnOptions?: string[];
  parentSources?: ParentColumnSource[];
  siblingSplits: SiblingSplitConfig[];
  canEdit: boolean;
  autoVerify: boolean;
  onUpdateTableConfig: (patch: Partial<TableConfig>) => void;
  onAddInvariant?: (inv: BusinessInvariantConfig) => void;
  onShowUndoDelete: UndoDeleteNotifier;
}

export function SiblingSplitsAccordion({
  frameless,
  tableKey,
  drivingParentKey,
  drivingParentName,
  columnOptions,
  numericColumnOptions,
  parentNumericColumnOptions,
  parentColumnOptions = [],
  parentSources = [],
  siblingSplits,
  canEdit,
  autoVerify,
  onUpdateTableConfig,
  onAddInvariant,
  onShowUndoDelete,
}: SiblingSplitsAccordionProps) {
  const [editingSplitIdx, setEditingSplitIdx] = useState<number | null>(null);
  const [spName, setSpName] = useState('');
  const [spMode, setSpMode] = useState<SplitMode>('PARTITION');
  const [spCol, setSpCol] = useState<string | null>(numericColumnOptions[0] ?? null);
  const [spTotal, setSpTotal] = useState<number | string>(100);
  const [spTotalExpr, setSpTotalExpr] = useState('');
  const [spMinShare, setSpMinShare] = useState<number | string>('');
  const [spWhen, setSpWhen] = useState('');
  const [spDcCol, setSpDcCol] = useState<string | null>(null);
  const [spForeignCol, setSpForeignCol] = useState<string | null>(null);
  const [spFxRateCol, setSpFxRateCol] = useState<string | null>(null);
  const [spCurrencyCol, setSpCurrencyCol] = useState<string | null>(null);
  const [spBaseCurrency, setSpBaseCurrency] = useState('USD');

  useEscapeToCancel(editingSplitIdx != null, resetSplitForm);

  function resetSplitForm() {
    setEditingSplitIdx(null);
    setSpName('');
    setSpMode('PARTITION');
    setSpCol(numericColumnOptions[0] ?? null);
    setSpTotal(100);
    setSpTotalExpr('');
    setSpMinShare('');
    setSpWhen('');
    setSpDcCol(null);
    setSpForeignCol(null);
    setSpFxRateCol(null);
    setSpCurrencyCol(null);
    setSpBaseCurrency('USD');
  }

  function startEditSplit(idx: number) {
    const s = siblingSplits[idx];
    setEditingSplitIdx(idx);
    setSpName(s.name ?? '');
    setSpMode(s.mode ?? 'PARTITION');
    setSpCol(s.column);
    setSpTotal(s.targetTotal ?? 100);
    setSpTotalExpr(s.targetTotalExpression ?? '');
    setSpMinShare(s.minShare ?? '');
    setSpWhen(s.when ?? '');
    setSpDcCol(s.debitCreditColumn ?? null);
    setSpForeignCol(s.foreignAmountColumn ?? null);
    setSpFxRateCol(s.fxRateColumn ?? null);
    setSpCurrencyCol(s.currencyColumn ?? null);
    setSpBaseCurrency(s.baseCurrency ?? 'USD');
  }

  function saveSiblingSplit() {
    if (!canEdit || !spCol) return;
    const isBalanced = spMode === 'BALANCED_PAIRS' || spMode === 'FX_BALANCED_PAIRS';
    const isFx = spMode === 'FX_BALANCED_PAIRS';
    const name = spName.trim() || `${spMode} on ${spCol}`;
    const totalNum = spTotalExpr.trim() ? undefined : spTotal !== '' ? Number(spTotal) : undefined;
    const next: SiblingSplitConfig = {
      name,
      parentTable: drivingParentKey || undefined,
      mode: spMode,
      column: spCol,
      when: spWhen.trim() || undefined,
      targetTotal: isBalanced ? undefined : totalNum,
      targetTotalExpression: isBalanced ? undefined : spTotalExpr.trim() || undefined,
      minShare: spMinShare !== '' ? Number(spMinShare) : undefined,
      debitCreditColumn: isBalanced && spDcCol ? spDcCol : undefined,
      foreignAmountColumn: isFx && spForeignCol ? spForeignCol : undefined,
      fxRateColumn: isFx && spFxRateCol ? spFxRateCol : undefined,
      currencyColumn: isFx && spCurrencyCol ? spCurrencyCol : undefined,
      baseCurrency: isFx ? spBaseCurrency.trim() || 'USD' : undefined,
    };
    const updated =
      editingSplitIdx != null
        ? siblingSplits.map((item, i) => (i === editingSplitIdx ? next : item))
        : [...siblingSplits, next];
    onUpdateTableConfig({ siblingSplits: updated });
    if (editingSplitIdx == null && autoVerify && onAddInvariant && spMode === 'PARTITION' && totalNum != null) {
      onAddInvariant({
        name: `Verify: ${name}`,
        type: 'SIBLING_SUM',
        table: tableKey,
        when: spWhen.trim() || undefined,
        sumColumn: spCol,
        expectedTotal: totalNum,
        tolerance: 0,
      });
    }
    resetSplitForm();
  }

  const isBalanced = spMode === 'BALANCED_PAIRS' || spMode === 'FX_BALANCED_PAIRS';
  const splitParentCol = parseAnchorParentCol(spTotalExpr);
  const splitParentDropdownData = [
    { value: '__FIXED__', label: 'Use Fixed Total Above' },
    ...parentNumericColumnOptions.map((c) => ({
      value: `col::${c}`,
      label: `Match ${drivingParentName ?? 'parent'}.${c}`,
    })),
  ];
  const splitParentDropdownValue = splitParentCol ? `col::${splitParentCol}` : !spTotalExpr.trim() ? '__FIXED__' : null;

  return (
    <RuleSectionFrame
      frameless={frameless}
      value="splits"
      icon={<Percent size={16} />}
      ruleId="splits"
      badge={
        siblingSplits.length > 0 ? (
          <Badge size="xs" color="gray">
            {siblingSplits.length}
          </Badge>
        ) : undefined
      }
    >
      <Stack gap="sm">
        <Text size="xs" c="dimmed">
          Make all sibling rows for a parent add up to an exact total (e.g. <Code>100.00</Code> or a parent column), or
          balance <Code>DEBIT == CREDIT</Code> (including multi-currency FX) ledger entries with an optional parent{' '}
          <Code>when</Code> guard.
        </Text>
        {siblingSplits.length > 0 && (
          <Table withTableBorder fz="xs">
            <Table.Thead>
              <Table.Tr>
                <Table.Th>Name</Table.Th>
                <Table.Th>Mode</Table.Th>
                <Table.Th>Column</Table.Th>
                <Table.Th>Target Total</Table.Th>
                {canEdit && <Table.Th w={72} />}
              </Table.Tr>
            </Table.Thead>
            <Table.Tbody>
              {withStableKeys(siblingSplits, (s) => `${s.name ?? ''}|${s.column}|${s.mode ?? ''}`).map(
                ({ item: s, key, index: i }) => (
                  <Table.Tr key={key} bg={editingSplitIdx === i ? 'var(--mantine-color-gray-light)' : undefined}>
                    <Table.Td fw={500}>
                      {s.name || `Split ${i + 1}`}
                      {s.when && (
                        <Text size="11px" c="dimmed">
                          when {formatSpelToPlainEnglish(s.when)}
                        </Text>
                      )}
                    </Table.Td>
                    <Table.Td>
                      <Badge size="xs" variant="light">
                        {s.mode === 'FX_BALANCED_PAIRS'
                          ? `FX Balanced (${s.baseCurrency ?? 'USD'})`
                          : s.mode === 'BALANCED_PAIRS'
                            ? 'Debits = Credits'
                            : 'Exact Total'}
                      </Badge>
                    </Table.Td>
                    <Table.Td>
                      <Code>{s.column}</Code>
                    </Table.Td>
                    <Table.Td>
                      {s.targetTotalExpression
                        ? formatSpelToPlainEnglish(s.targetTotalExpression)
                        : (s.targetTotal ?? 'Auto balanced')}
                    </Table.Td>
                    {canEdit && (
                      <Table.Td>
                        <RuleRowActions
                          editLabel="Edit split"
                          deleteLabel="Delete split"
                          editColor="gray"
                          nowrap
                          onEdit={() => startEditSplit(i)}
                          onDelete={() => {
                            const prev = siblingSplits;
                            onUpdateTableConfig({ siblingSplits: siblingSplits.filter((_, idx) => idx !== i) });
                            if (editingSplitIdx === i) resetSplitForm();
                            onShowUndoDelete(`Removed "${s.name || `Split ${i + 1}`}"`, { siblingSplits: prev });
                          }}
                        />
                      </Table.Td>
                    )}
                  </Table.Tr>
                )
              )}
            </Table.Tbody>
          </Table>
        )}
        {canEdit && (
          <Card withBorder p="xs" radius="sm">
            <Stack gap="xs">
              <RuleFormHeader
                title={editingSplitIdx != null ? `Editing Split #${editingSplitIdx + 1}` : 'Add Exact Total Split'}
                color={editingSplitIdx != null ? 'gray' : 'dimmed'}
                isEditing={editingSplitIdx != null}
                onCancel={resetSplitForm}
              />
              <SimpleGrid cols={{ base: 1, sm: 2 }} spacing="xs">
                <TextInput
                  size="xs"
                  label="Rule Name"
                  placeholder="Cost-center 100% split"
                  value={spName}
                  onChange={(e) => setSpName(e.currentTarget.value)}
                />
                <Select
                  size="xs"
                  label="Split Behavior"
                  data={SPLIT_MODE_OPTIONS}
                  value={spMode}
                  onChange={(v) => setSpMode((v as SplitMode) || 'PARTITION')}
                />
                <Select
                  size="xs"
                  label="Numeric Column"
                  data={numericColumnOptions}
                  value={spCol}
                  onChange={setSpCol}
                />
                <NumberInput
                  size="xs"
                  label="Fixed Total"
                  value={spTotal}
                  onChange={setSpTotal}
                  disabled={isBalanced || Boolean(spTotalExpr.trim())}
                />
              </SimpleGrid>
              <SimpleGrid cols={{ base: 1, sm: 3 }} spacing="xs">
                <Select
                  size="xs"
                  label="Match Parent Column Total (optional)"
                  disabled={isBalanced}
                  data={splitParentDropdownData}
                  value={splitParentDropdownValue}
                  placeholder={spTotalExpr || 'Use Fixed Total Above'}
                  onChange={(v) => {
                    if (!v || v === '__FIXED__') setSpTotalExpr('');
                    else if (v.startsWith('col::')) setSpTotalExpr(`#parent['${v.slice(5)}']`);
                  }}
                />
                <NumberInput
                  size="xs"
                  label="Min Share per Row (opt)"
                  min={0}
                  value={spMinShare}
                  onChange={setSpMinShare}
                />
                {isBalanced ? (
                  <Select
                    size="xs"
                    label="Debit / Credit Indicator Column"
                    clearable
                    data={columnOptions}
                    value={spDcCol}
                    onChange={setSpDcCol}
                  />
                ) : (
                  <div />
                )}
              </SimpleGrid>
              {spMode === 'FX_BALANCED_PAIRS' && (
                <SimpleGrid cols={{ base: 1, sm: 4 }} spacing="xs">
                  <Select
                    size="xs"
                    label="Foreign Amount Column"
                    clearable
                    data={numericColumnOptions}
                    value={spForeignCol}
                    onChange={setSpForeignCol}
                  />
                  <Select
                    size="xs"
                    label="FX Rate Column"
                    clearable
                    data={numericColumnOptions}
                    value={spFxRateCol}
                    onChange={setSpFxRateCol}
                  />
                  <Select
                    size="xs"
                    label="Currency Column"
                    clearable
                    data={columnOptions}
                    value={spCurrencyCol}
                    onChange={setSpCurrencyCol}
                  />
                  <TextInput
                    size="xs"
                    label="Base Currency"
                    placeholder="USD"
                    value={spBaseCurrency}
                    onChange={(e) => setSpBaseCurrency(e.currentTarget.value.toUpperCase())}
                  />
                </SimpleGrid>
              )}
              <VisualConditionBuilder
                variable="parent"
                columns={parentColumnOptions}
                parentSources={parentSources}
                value={spWhen}
                onChange={setSpWhen}
                label="Optional parent condition (when)"
                placeholderValue="e.g. POSTED"
              />
              <Group justify="flex-end">
                <Button
                  size="xs"
                  leftSection={editingSplitIdx != null ? <Check size={13} /> : <Plus size={13} />}
                  onClick={saveSiblingSplit}
                  disabled={!spCol}
                >
                  {editingSplitIdx != null ? 'Update Split' : 'Add Split Rule'}
                </Button>
              </Group>
            </Stack>
          </Card>
        )}
      </Stack>
    </RuleSectionFrame>
  );
}
