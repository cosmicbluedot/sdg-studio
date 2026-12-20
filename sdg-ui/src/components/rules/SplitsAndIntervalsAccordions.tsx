import { useMemo, useState } from 'react';
import {
  Accordion,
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
  Switch,
  Table,
  Text,
  TextInput,
} from '@mantine/core';
import { Calendar, Check, Link2, Percent, Plus } from 'lucide-react';
import {
  formatSqlTableName,
  formatTableId,
  type BusinessInvariantConfig,
  type ForeignKeyDef,
  type NonOverlappingRangeConfig,
  type ScopedFkFallbackPolicy,
  type ScopedForeignKeyConfig,
  type SiblingSplitConfig,
  type TableConfig,
  type TableDef,
} from '../../types';
import { formatSpelToPlainEnglish } from '../VisualConditionBuilder';
import { withStableKeys } from '../../utils/listKeys';
import {
  parseAnchorParentCol,
  RuleAccordionHeader,
  RuleFormHeader,
  RuleRowActions,
  useEscapeToCancel,
  type UndoDeleteNotifier,
} from './ruleAccordionShared';

const SPLIT_MODE_OPTIONS = [
  { value: 'PARTITION', label: 'Split to Exact Total (e.g. 100%)' },
  { value: 'BALANCED_PAIRS', label: 'Double-Entry Balance (Debits = Credits)' },
];

interface SplitsAndIntervalsAccordionsProps {
  tableKey: string;
  allTables: TableDef[];
  hasParentFks: boolean;
  externalParentFks: ForeignKeyDef[];
  drivingParentKey: string | null;
  drivingParentName?: string;
  columnOptions: string[];
  numericColumnOptions: string[];
  dateColumnOptions: string[];
  parentNumericColumnOptions: string[];
  anchorDropdownData: { value: string; label: string }[];
  siblingSplits: SiblingSplitConfig[];
  scopedFks: ScopedForeignKeyConfig[];
  nonOverlappingRanges: NonOverlappingRangeConfig[];
  canEdit: boolean;
  autoVerify: boolean;
  onUpdateTableConfig: (patch: Partial<TableConfig>) => void;
  onAddInvariant?: (inv: BusinessInvariantConfig) => void;
  onShowUndoDelete: UndoDeleteNotifier;
}

export function SplitsAndIntervalsAccordions({
  tableKey,
  allTables,
  hasParentFks,
  externalParentFks,
  drivingParentKey,
  drivingParentName,
  columnOptions,
  numericColumnOptions,
  dateColumnOptions,
  parentNumericColumnOptions,
  anchorDropdownData,
  siblingSplits,
  scopedFks,
  nonOverlappingRanges,
  canEdit,
  autoVerify,
  onUpdateTableConfig,
  onAddInvariant,
  onShowUndoDelete,
}: SplitsAndIntervalsAccordionsProps) {
  // Sibling split form + edit index
  const [editingSplitIdx, setEditingSplitIdx] = useState<number | null>(null);
  const [spName, setSpName] = useState('');
  const [spMode, setSpMode] = useState<'PARTITION' | 'BALANCED_PAIRS'>('PARTITION');
  const [spCol, setSpCol] = useState<string | null>(numericColumnOptions[0] ?? null);
  const [spTotal, setSpTotal] = useState<number | string>(100);
  const [spTotalExpr, setSpTotalExpr] = useState('');
  const [spMinShare, setSpMinShare] = useState<number | string>('');
  const [spDcCol, setSpDcCol] = useState<string | null>(null);

  // Same-Owner (Scoped) Foreign Key form + edit index
  const [editingSfkIdx, setEditingSfkIdx] = useState<number | null>(null);
  const [sfkName, setSfkName] = useState('');
  const [sfkFkCol, setSfkFkCol] = useState<string | null>(null);
  const [sfkMatchCol, setSfkMatchCol] = useState<string | null>(null);
  const [sfkLocalCol, setSfkLocalCol] = useState<string | null>(null);
  const [sfkFallback, setSfkFallback] = useState<ScopedFkFallbackPolicy>('NULL_IF_NULLABLE');

  // Non-Overlapping Date Intervals form + edit index
  const [editingNrIdx, setEditingNrIdx] = useState<number | null>(null);
  const [nrName, setNrName] = useState('');
  const [nrStartCol, setNrStartCol] = useState<string | null>(dateColumnOptions[0] ?? null);
  const [nrEndCol, setNrEndCol] = useState<string | null>(dateColumnOptions[1] ?? null);
  const [nrPartitionCols, setNrPartitionCols] = useState<string[]>([]);
  const [nrAnchorExpr, setNrAnchorExpr] = useState('');
  const [nrDurMin, setNrDurMin] = useState<number | string>(2);
  const [nrDurMax, setNrDurMax] = useState<number | string>(7);
  const [nrGapMin, setNrGapMin] = useState<number | string>(1);
  const [nrGapMax, setNrGapMax] = useState<number | string>(14);
  const [nrContiguous, setNrContiguous] = useState(false);
  const [nrBizDays, setNrBizDays] = useState(false);
  const [nrMaxConcurrent, setNrMaxConcurrent] = useState<number | string>(1);
  const [nrBlackouts, setNrBlackouts] = useState('');

  useEscapeToCancel(editingSplitIdx != null || editingSfkIdx != null || editingNrIdx != null, () => {
    resetSplitForm();
    resetSfkForm();
    resetNrForm();
  });

  // ---- Handlers: Sibling Splits ----
  function resetSplitForm() {
    setEditingSplitIdx(null);
    setSpName('');
    setSpMode('PARTITION');
    setSpCol(numericColumnOptions[0] ?? null);
    setSpTotal(100);
    setSpTotalExpr('');
    setSpMinShare('');
    setSpDcCol(null);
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
    setSpDcCol(s.debitCreditColumn ?? null);
  }

  function saveSiblingSplit() {
    if (!canEdit || !spCol) return;
    const name = spName.trim() || `${spMode} on ${spCol}`;
    const totalNum = spTotalExpr.trim() ? undefined : spTotal !== '' ? Number(spTotal) : undefined;
    const next: SiblingSplitConfig = {
      name,
      mode: spMode,
      column: spCol,
      targetTotal: totalNum,
      targetTotalExpression: spTotalExpr.trim() || undefined,
      minShare: spMinShare !== '' ? Number(spMinShare) : undefined,
      debitCreditColumn: spMode === 'BALANCED_PAIRS' && spDcCol ? spDcCol : undefined,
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
        sumColumn: spCol,
        expectedTotal: totalNum,
        tolerance: 0,
      });
    }
    resetSplitForm();
  }

  // ---- Handlers: Same-Owner (Scoped) Foreign Keys ----
  const scopedFkTargetCols = useMemo(() => {
    if (!sfkFkCol) return [];
    const matchedFk = externalParentFks.find((fk) => fk.sourceColumns[0] === sfkFkCol);
    if (!matchedFk) return [];
    const targetFq = formatTableId(matchedFk.targetTable);
    const targetDef = allTables.find((t) => formatTableId(t.id) === targetFq || formatSqlTableName(t.id) === targetFq);
    return targetDef?.columns.map((c) => c.name) ?? [];
  }, [sfkFkCol, externalParentFks, allTables]);

  function resetSfkForm() {
    setEditingSfkIdx(null);
    setSfkName('');
    setSfkFkCol(null);
    setSfkMatchCol(null);
    setSfkLocalCol(null);
    setSfkFallback('NULL_IF_NULLABLE');
  }

  function startEditSfk(idx: number) {
    const sfk = scopedFks[idx];
    setEditingSfkIdx(idx);
    setSfkName(sfk.name ?? '');
    setSfkFkCol(sfk.fkColumns[0] ?? null);
    setSfkMatchCol(sfk.matchColumn ?? null);
    setSfkLocalCol(sfk.localColumn ?? null);
    setSfkFallback(sfk.fallbackPolicy ?? 'NULL_IF_NULLABLE');
  }

  function saveScopedFk() {
    if (!canEdit || !sfkFkCol || !sfkMatchCol || !sfkLocalCol) return;
    const matchedFk = externalParentFks.find((fk) => fk.sourceColumns[0] === sfkFkCol);
    const fkCols = matchedFk ? matchedFk.sourceColumns : [sfkFkCol];
    const name = sfkName.trim() || `${sfkFkCol} matches ${sfkLocalCol}`;
    const next: ScopedForeignKeyConfig = {
      name,
      fkColumns: fkCols,
      matchColumn: sfkMatchCol,
      localColumn: sfkLocalCol,
      fallbackPolicy: sfkFallback,
    };
    const updated =
      editingSfkIdx != null ? scopedFks.map((item, i) => (i === editingSfkIdx ? next : item)) : [...scopedFks, next];
    onUpdateTableConfig({ scopedForeignKeys: updated });
    if (editingSfkIdx == null && autoVerify && onAddInvariant) {
      onAddInvariant({
        name: `Verify: ${name}`,
        type: 'SCOPED_FK',
        table: tableKey,
        fkColumns: fkCols,
        matchColumn: sfkMatchCol,
        localColumn: sfkLocalCol,
      });
    }
    resetSfkForm();
  }

  // ---- Handlers: Non-Overlapping Date Intervals ----
  function resetNrForm() {
    setEditingNrIdx(null);
    setNrName('');
    setNrStartCol(dateColumnOptions[0] ?? null);
    setNrEndCol(dateColumnOptions[1] ?? null);
    setNrPartitionCols([]);
    setNrAnchorExpr('');
    setNrDurMin(2);
    setNrDurMax(7);
    setNrGapMin(1);
    setNrGapMax(14);
    setNrContiguous(false);
    setNrBizDays(false);
    setNrMaxConcurrent(1);
    setNrBlackouts('');
  }

  function startEditNr(idx: number) {
    const nr = nonOverlappingRanges[idx];
    setEditingNrIdx(idx);
    setNrName(nr.name ?? '');
    setNrStartCol(nr.startColumn ?? null);
    setNrEndCol(nr.endColumn ?? null);
    setNrPartitionCols(nr.partitionColumns ?? []);
    setNrAnchorExpr(nr.anchorDateExpression ?? '');
    setNrDurMin(nr.minDurationDays ?? 2);
    setNrDurMax(nr.maxDurationDays ?? 7);
    setNrGapMin(nr.minGapDays ?? 1);
    setNrGapMax(nr.maxGapDays ?? 14);
    setNrContiguous(Boolean(nr.contiguous));
    setNrBizDays(Boolean(nr.businessDaysOnly));
    setNrMaxConcurrent(nr.maxConcurrent ?? 1);
    setNrBlackouts((nr.blackoutDates ?? []).join(', '));
  }

  function saveNonOverlappingRange() {
    if (!canEdit || !nrStartCol || !nrEndCol || nrStartCol === nrEndCol) return;
    const dMin = Math.max(0, Number(nrDurMin) || 0);
    const dMax = Math.max(dMin, Number(nrDurMax) || dMin);
    const gMin = Math.max(0, Number(nrGapMin) || 0);
    const gMax = Math.max(gMin, Number(nrGapMax) || gMin);
    const maxConc = Math.max(1, Number(nrMaxConcurrent) || 1);
    const blackouts = nrBlackouts
      .split(',')
      .map((s) => s.trim())
      .filter(Boolean);
    const name = nrName.trim() || `No overlap on ${nrStartCol}..${nrEndCol}`;
    const next: NonOverlappingRangeConfig = {
      name,
      parentTable: drivingParentKey || undefined,
      partitionColumns: nrPartitionCols.length > 0 ? nrPartitionCols : undefined,
      startColumn: nrStartCol,
      endColumn: nrEndCol,
      anchorDateExpression: nrAnchorExpr.trim() || undefined,
      minDurationDays: dMin,
      maxDurationDays: dMax,
      minGapDays: nrContiguous ? 0 : gMin,
      maxGapDays: nrContiguous ? 0 : gMax,
      contiguous: nrContiguous || undefined,
      businessDaysOnly: nrBizDays || undefined,
      maxConcurrent: maxConc,
      blackoutDates: blackouts.length > 0 ? blackouts : undefined,
    };
    const updated =
      editingNrIdx != null
        ? nonOverlappingRanges.map((item, i) => (i === editingNrIdx ? next : item))
        : [...nonOverlappingRanges, next];
    onUpdateTableConfig({ nonOverlappingRanges: updated });
    if (editingNrIdx == null && autoVerify && onAddInvariant) {
      onAddInvariant({
        name: `Verify: ${name}`,
        type: 'NON_OVERLAPPING_RANGE',
        table: tableKey,
        columns: nrPartitionCols.length > 0 ? nrPartitionCols : undefined,
        startColumn: nrStartCol,
        endColumn: nrEndCol,
        maxConcurrent: maxConc,
      });
    }
    resetNrForm();
  }

  // Friendly Parent Column Total dropdown for Exact Total Splits
  const splitParentCol = parseAnchorParentCol(spTotalExpr);
  const splitParentDropdownData = [
    { value: '__FIXED__', label: 'Use Fixed Total Above' },
    ...parentNumericColumnOptions.map((c) => ({
      value: `col::${c}`,
      label: `Match ${drivingParentName ?? 'parent'}.${c}`,
    })),
  ];
  const splitParentDropdownValue = splitParentCol ? `col::${splitParentCol}` : !spTotalExpr.trim() ? '__FIXED__' : null;
  const nrAnchorCol = parseAnchorParentCol(nrAnchorExpr);

  return (
    <>
      {/* 3. Exact Total Splits */}
      {hasParentFks && (
        <Accordion.Item value="splits">
          <RuleAccordionHeader
            icon={<Percent size={16} />}
            ruleId="splits"
            badge={
              siblingSplits.length > 0 ? (
                <Badge size="xs" color="gray">
                  {siblingSplits.length}
                </Badge>
              ) : undefined
            }
          />
          <Accordion.Panel>
            <Stack gap="sm">
              <Text size="xs" c="dimmed">
                Make all sibling rows for a parent add up to an exact total (e.g. <Code>100.00</Code> or a parent
                column), or balance <Code>DEBIT == CREDIT</Code> ledger entries.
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
                          <Table.Td fw={500}>{s.name || `Split ${i + 1}`}</Table.Td>
                          <Table.Td>
                            <Badge size="xs" variant="light">
                              {s.mode === 'BALANCED_PAIRS' ? 'Debits = Credits' : 'Exact Total'}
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
                      title={
                        editingSplitIdx != null ? `Editing Split #${editingSplitIdx + 1}` : 'Add Exact Total Split'
                      }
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
                        onChange={(v) => setSpMode((v as 'PARTITION' | 'BALANCED_PAIRS') || 'PARTITION')}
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
                        disabled={spMode === 'BALANCED_PAIRS' || Boolean(spTotalExpr.trim())}
                      />
                    </SimpleGrid>
                    <SimpleGrid cols={{ base: 1, sm: 3 }} spacing="xs">
                      <Select
                        size="xs"
                        label="Match Parent Column Total (optional)"
                        disabled={spMode === 'BALANCED_PAIRS'}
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
                      {spMode === 'BALANCED_PAIRS' ? (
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
          </Accordion.Panel>
        </Accordion.Item>
      )}

      {/* 3b. Same-Owner (Tenant-Scoped) Foreign Keys */}
      {(externalParentFks.length >= 2 || scopedFks.length > 0) && (
        <Accordion.Item value="scoped-fk">
          <RuleAccordionHeader
            icon={<Link2 size={16} />}
            ruleId="scoped-fk"
            badge={
              scopedFks.length > 0 ? (
                <Badge size="xs" color="gray">
                  {scopedFks.length}
                </Badge>
              ) : undefined
            }
          />
          <Accordion.Panel>
            <Stack gap="xs">
              <Text size="xs" c="dimmed">
                Prevent cross-tenant data leaks in diamond joins: require a foreign key (e.g.{' '}
                <code>bank_account_id</code>) to only pick parent rows that share the same owner column (e.g.{' '}
                <code>org_id</code>) as this row.
              </Text>
              {withStableKeys(
                scopedFks,
                (sfk) => `${sfk.name ?? ''}|${sfk.fkColumns.join(',')}|${sfk.localColumn}`
              ).map(({ item: sfk, key, index: i }) => (
                <Group
                  key={key}
                  justify="space-between"
                  p={8}
                  bg={editingSfkIdx === i ? 'var(--mantine-color-gray-light)' : undefined}
                  style={{ border: '1px solid var(--mantine-color-default-border)', borderRadius: 6 }}
                >
                  <Group gap="xs" wrap="wrap">
                    <Badge size="xs" color="gray" variant="light">
                      Same-Owner
                    </Badge>
                    <Text size="xs" fw={600}>
                      {sfk.name || sfk.fkColumns.join(', ')}
                    </Text>
                    <Code>
                      {sfk.fkColumns.join(', ')} → parent.{sfk.matchColumn} == {sfk.localColumn}
                    </Code>
                    <Badge size="xs" color="gray" variant="outline">
                      {sfk.fallbackPolicy ?? 'NULL_IF_NULLABLE'}
                    </Badge>
                  </Group>
                  {canEdit && (
                    <RuleRowActions
                      editLabel="Edit rule"
                      deleteLabel="Delete rule"
                      editColor="gray"
                      onEdit={() => startEditSfk(i)}
                      onDelete={() => {
                        const prev = scopedFks;
                        onUpdateTableConfig({ scopedForeignKeys: scopedFks.filter((_, idx) => idx !== i) });
                        if (editingSfkIdx === i) resetSfkForm();
                        onShowUndoDelete(`Removed "${sfk.name || 'Scoped FK'}"`, { scopedForeignKeys: prev });
                      }}
                    />
                  )}
                </Group>
              ))}
              {canEdit && (
                <Card withBorder p="xs" radius="sm">
                  <Stack gap="xs">
                    {editingSfkIdx != null && (
                      <RuleFormHeader
                        title={`Editing Same-Owner FK #${editingSfkIdx + 1}`}
                        color="gray"
                        isEditing
                        onCancel={resetSfkForm}
                      />
                    )}
                    <SimpleGrid cols={{ base: 1, sm: 5 }} spacing="xs">
                      <TextInput
                        size="xs"
                        label="Rule Name"
                        placeholder="Same-org bank account"
                        value={sfkName}
                        onChange={(e) => setSfkName(e.currentTarget.value)}
                      />
                      <Select
                        size="xs"
                        label="Foreign Key Column to Restrict"
                        data={externalParentFks.map((fk) => ({
                          value: fk.sourceColumns[0],
                          label: `${fk.sourceColumns.join(', ')} → ${fk.targetTable.name}`,
                        }))}
                        value={sfkFkCol}
                        onChange={(v) => {
                          setSfkFkCol(v);
                          setSfkMatchCol(null);
                        }}
                      />
                      <Select
                        size="xs"
                        label="Owner Column on Target Table"
                        placeholder={sfkFkCol ? 'Pick parent column' : 'Pick FK first'}
                        data={scopedFkTargetCols}
                        value={sfkMatchCol}
                        onChange={setSfkMatchCol}
                        disabled={!sfkFkCol}
                      />
                      <Select
                        size="xs"
                        label="Matching Owner Column on This Table"
                        data={columnOptions}
                        value={sfkLocalCol}
                        onChange={setSfkLocalCol}
                      />
                      <Select
                        size="xs"
                        label="If Owner Has No Matching Record"
                        data={[
                          { value: 'NULL_IF_NULLABLE', label: 'Leave NULL (if nullable)' },
                          { value: 'ANY_PARENT', label: 'Fallback to any parent' },
                          { value: 'ERROR', label: 'Fail run strictly' },
                        ]}
                        value={sfkFallback}
                        onChange={(v) => setSfkFallback((v as ScopedFkFallbackPolicy) || 'NULL_IF_NULLABLE')}
                      />
                    </SimpleGrid>
                    <Group justify="flex-end">
                      <Button
                        size="xs"
                        color={editingSfkIdx != null ? 'gray' : undefined}
                        leftSection={editingSfkIdx != null ? <Check size={13} /> : <Plus size={13} />}
                        disabled={!sfkFkCol || !sfkMatchCol || !sfkLocalCol}
                        onClick={saveScopedFk}
                      >
                        {editingSfkIdx != null ? 'Update Same-Owner FK' : 'Add Same-Owner FK'}
                      </Button>
                    </Group>
                  </Stack>
                </Card>
              )}
            </Stack>
          </Accordion.Panel>
        </Accordion.Item>
      )}

      {/* 3c. Non-Overlapping Date Intervals (Bookings / Schedules / Effective Windows) */}
      {(dateColumnOptions.length >= 2 || nonOverlappingRanges.length > 0) && (
        <Accordion.Item value="intervals">
          <RuleAccordionHeader
            icon={<Calendar size={16} />}
            ruleId="intervals"
            badge={
              nonOverlappingRanges.length > 0 ? (
                <Badge size="xs" color="orange">
                  {nonOverlappingRanges.length}
                </Badge>
              ) : undefined
            }
          />
          <Accordion.Panel>
            <Stack gap="xs">
              <Text size="xs" c="dimmed">
                Schedule conflict-free date ranges per resource or parent (e.g. room bookings, physician shifts, or
                contiguous rate windows) with optional capacity limits, Mon–Fri business-day snapping, and blackout
                dates.
              </Text>
              {withStableKeys(nonOverlappingRanges, (nr) => `${nr.name ?? ''}|${nr.startColumn}|${nr.endColumn}`).map(
                ({ item: nr, key, index: i }) => (
                  <Group
                    key={key}
                    justify="space-between"
                    p={8}
                    bg={editingNrIdx === i ? 'var(--mantine-color-orange-light)' : undefined}
                    style={{ border: '1px solid var(--mantine-color-default-border)', borderRadius: 6 }}
                  >
                    <Group gap="xs" wrap="wrap">
                      <Badge size="xs" color="orange" variant="light">
                        {nr.contiguous ? 'Contiguous' : `Max ${nr.maxConcurrent ?? 1} concurrent`}
                      </Badge>
                      <Text size="xs" fw={600}>
                        {nr.name || `${nr.startColumn}..${nr.endColumn}`}
                      </Text>
                      <Code>
                        [{nr.startColumn} .. {nr.endColumn}] ({nr.minDurationDays ?? 1}–{nr.maxDurationDays ?? 7}d)
                        {nr.partitionColumns?.length ? ` per (${nr.partitionColumns.join(', ')})` : ''}
                      </Code>
                    </Group>
                    {canEdit && (
                      <RuleRowActions
                        editLabel="Edit schedule rule"
                        deleteLabel="Delete schedule rule"
                        editColor="yellow.8"
                        onEdit={() => startEditNr(i)}
                        onDelete={() => {
                          const prev = nonOverlappingRanges;
                          onUpdateTableConfig({
                            nonOverlappingRanges: nonOverlappingRanges.filter((_, idx) => idx !== i),
                          });
                          if (editingNrIdx === i) resetNrForm();
                          onShowUndoDelete(`Removed "${nr.name || 'Non-overlapping schedule'}"`, {
                            nonOverlappingRanges: prev,
                          });
                        }}
                      />
                    )}
                  </Group>
                )
              )}
              {canEdit && (
                <Card withBorder p="xs" radius="sm">
                  <Stack gap="xs">
                    {editingNrIdx != null && (
                      <RuleFormHeader
                        title={`Editing Interval Rule #${editingNrIdx + 1}`}
                        color="yellow.8"
                        isEditing
                        onCancel={resetNrForm}
                      />
                    )}
                    <SimpleGrid cols={{ base: 1, sm: 2 }} spacing="xs">
                      <TextInput
                        size="xs"
                        label="Rule Name"
                        placeholder="Exclusive room booking"
                        value={nrName}
                        onChange={(e) => setNrName(e.currentTarget.value)}
                      />
                      <Select
                        size="xs"
                        label="Start Date Column"
                        data={dateColumnOptions}
                        value={nrStartCol}
                        onChange={setNrStartCol}
                      />
                      <Select
                        size="xs"
                        label="End Date Column"
                        data={dateColumnOptions}
                        value={nrEndCol}
                        onChange={setNrEndCol}
                      />
                      <Select
                        size="xs"
                        label="Earliest Start Date"
                        data={anchorDropdownData}
                        value={nrAnchorCol ? `col::${nrAnchorCol}` : !nrAnchorExpr ? '__NONE__' : null}
                        onChange={(v) => {
                          if (!v || v === '__NONE__') setNrAnchorExpr('');
                          else if (v.startsWith('col::')) setNrAnchorExpr(`#parent['${v.slice(5)}']`);
                        }}
                      />
                    </SimpleGrid>
                    <SimpleGrid cols={{ base: 1, sm: 5 }} spacing="xs">
                      <MultiSelect
                        size="xs"
                        label="No Overlap Per (opt)"
                        placeholder="Blank = per parent"
                        data={columnOptions}
                        value={nrPartitionCols}
                        onChange={setNrPartitionCols}
                      />
                      <NumberInput size="xs" label="Min Duration (d)" min={0} value={nrDurMin} onChange={setNrDurMin} />
                      <NumberInput size="xs" label="Max Duration (d)" min={0} value={nrDurMax} onChange={setNrDurMax} />
                      <NumberInput
                        size="xs"
                        label="Min Gap (d)"
                        min={0}
                        value={nrGapMin}
                        onChange={setNrGapMin}
                        disabled={nrContiguous}
                      />
                      <NumberInput
                        size="xs"
                        label="Max Gap (d)"
                        min={0}
                        value={nrGapMax}
                        onChange={setNrGapMax}
                        disabled={nrContiguous}
                      />
                    </SimpleGrid>
                    <Group align="flex-end" gap="sm" wrap="wrap">
                      <NumberInput
                        size="xs"
                        label="Max Allowed at Same Time"
                        min={1}
                        max={100}
                        w={165}
                        value={nrMaxConcurrent}
                        onChange={setNrMaxConcurrent}
                      />
                      <TextInput
                        size="xs"
                        label="Blackout Dates (YYYY-MM-DD, comma-sep)"
                        placeholder="2026-07-04, 2026-12-25"
                        style={{ flex: 1, minWidth: 200 }}
                        value={nrBlackouts}
                        onChange={(e) => setNrBlackouts(e.currentTarget.value)}
                      />
                      <Switch
                        size="xs"
                        label="Back-to-back (no gap)"
                        pb={6}
                        checked={nrContiguous}
                        onChange={(e) => setNrContiguous(e.currentTarget.checked)}
                      />
                      <Switch
                        size="xs"
                        label="Business days (Mon–Fri)"
                        pb={6}
                        checked={nrBizDays}
                        onChange={(e) => setNrBizDays(e.currentTarget.checked)}
                      />
                      <Button
                        size="xs"
                        color={editingNrIdx != null ? 'orange' : undefined}
                        leftSection={editingNrIdx != null ? <Check size={13} /> : <Plus size={13} />}
                        disabled={!nrStartCol || !nrEndCol || nrStartCol === nrEndCol}
                        onClick={saveNonOverlappingRange}
                      >
                        {editingNrIdx != null ? 'Update Schedule' : 'Add Schedule'}
                      </Button>
                    </Group>
                  </Stack>
                </Card>
              )}
            </Stack>
          </Accordion.Panel>
        </Accordion.Item>
      )}
    </>
  );
}
