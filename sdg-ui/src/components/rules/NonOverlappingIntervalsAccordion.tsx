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
  Switch,
  Text,
  TextInput,
} from '@mantine/core';
import { Calendar, Check, Plus } from 'lucide-react';
import { useState } from 'react';
import type { BusinessInvariantConfig, NonOverlappingRangeConfig, TableConfig } from '../../types';
import { withStableKeys } from '../../utils/listKeys';
import {
  parseAnchorParentCol,
  RuleFormHeader,
  RuleRowActions,
  RuleSectionFrame,
  type UndoDeleteNotifier,
  useEscapeToCancel,
} from './ruleAccordionShared';

export interface NonOverlappingIntervalsAccordionProps {
  frameless?: boolean;
  tableKey: string;
  drivingParentKey: string | null;
  columnOptions: string[];
  dateColumnOptions: string[];
  anchorDropdownData: { value: string; label: string }[];
  nonOverlappingRanges: NonOverlappingRangeConfig[];
  canEdit: boolean;
  autoVerify: boolean;
  onUpdateTableConfig: (patch: Partial<TableConfig>) => void;
  onAddInvariant?: (inv: BusinessInvariantConfig) => void;
  onShowUndoDelete: UndoDeleteNotifier;
}

export function NonOverlappingIntervalsAccordion({
  frameless,
  tableKey,
  drivingParentKey,
  columnOptions,
  dateColumnOptions,
  anchorDropdownData,
  nonOverlappingRanges,
  canEdit,
  autoVerify,
  onUpdateTableConfig,
  onAddInvariant,
  onShowUndoDelete,
}: NonOverlappingIntervalsAccordionProps) {
  const [editingNrIdx, setEditingNrIdx] = useState<number | null>(null);
  const [nrName, setNrName] = useState('');
  const [nrStartCol, setNrStartCol] = useState<string | null>(dateColumnOptions[0] ?? null);
  const [nrEndCol, setNrEndCol] = useState<string | null>(dateColumnOptions[1] ?? null);
  const [nrPartitionCols, setNrPartitionCols] = useState<string[]>([]);
  const [nrAnchorExpr, setNrAnchorExpr] = useState('');
  const [nrMaxEndExpr, setNrMaxEndExpr] = useState('');
  const [nrDurMin, setNrDurMin] = useState<number | string>(2);
  const [nrDurMax, setNrDurMax] = useState<number | string>(7);
  const [nrGapMin, setNrGapMin] = useState<number | string>(1);
  const [nrGapMax, setNrGapMax] = useState<number | string>(14);
  const [nrContiguous, setNrContiguous] = useState(false);
  const [nrBizDays, setNrBizDays] = useState(false);
  const [nrMaxConcurrent, setNrMaxConcurrent] = useState<number | string>(1);
  const [nrBlackouts, setNrBlackouts] = useState('');

  useEscapeToCancel(editingNrIdx != null, resetNrForm);

  function resetNrForm() {
    setEditingNrIdx(null);
    setNrName('');
    setNrStartCol(dateColumnOptions[0] ?? null);
    setNrEndCol(dateColumnOptions[1] ?? null);
    setNrPartitionCols([]);
    setNrAnchorExpr('');
    setNrMaxEndExpr('');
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
    setNrMaxEndExpr(nr.maxEndDateExpression ?? '');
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
      maxEndDateExpression: nrMaxEndExpr.trim() || undefined,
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

  const nrAnchorCol = parseAnchorParentCol(nrAnchorExpr);

  return (
    <RuleSectionFrame
      frameless={frameless}
      value="intervals"
      icon={<Calendar size={16} />}
      ruleId="intervals"
      badge={
        nonOverlappingRanges.length > 0 ? (
          <Badge size="xs" color="orange">
            {nonOverlappingRanges.length}
          </Badge>
        ) : undefined
      }
    >
      <Stack gap="xs">
        <Text size="xs" c="dimmed">
          Schedule conflict-free date ranges per resource or parent (e.g. room bookings, physician shifts, or contiguous
          rate windows) with optional capacity limits, holiday/business-day snapping, and max-end capping.
        </Text>
        {withStableKeys(nonOverlappingRanges, (nr) => `${nr.name ?? ''}|${nr.startColumn}|${nr.endColumn}`).map(
          ({ item: nr, key, index: i }) => (
            <Group
              key={key}
              justify="space-between"
              p={8}
              bg={editingNrIdx === i ? 'var(--mantine-color-orange-light)' : undefined}
              style={{ border: '1px solid var(--sdg-border)', borderRadius: 6 }}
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
                  {nr.maxEndDateExpression ? ` ≤ ${nr.maxEndDateExpression}` : ''}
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
                <TextInput
                  size="xs"
                  label="Max End Date (opt)"
                  placeholder="COALESCE(parent.end_date, TODAY)"
                  ff="monospace"
                  style={{ flex: 1, minWidth: 200 }}
                  value={nrMaxEndExpr}
                  onChange={(e) => setNrMaxEndExpr(e.currentTarget.value)}
                />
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
    </RuleSectionFrame>
  );
}
