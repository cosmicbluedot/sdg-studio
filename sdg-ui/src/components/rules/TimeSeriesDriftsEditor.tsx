import {
  ActionIcon,
  Badge,
  Button,
  Card,
  Group,
  NumberInput,
  Paper,
  Select,
  SimpleGrid,
  Slider,
  Stack,
  Text,
  TextInput,
} from '@mantine/core';
import { Pencil, Plus, Trash2 } from 'lucide-react';
import { useMemo, useState } from 'react';
import {
  formatSqlTableName,
  formatTableId,
  type TableConfig,
  type TableDef,
  type TimeSeriesDriftConfig,
} from '../../types';
import { withStableKeys } from '../../utils/listKeys';
import { DriftPreviewChart } from '../CurvePreviewChart';

const NUMERIC_TYPES = new Set(['INTEGER', 'BIGINT', 'DECIMAL', 'DOUBLE']);

export function buildParentPathOptions(
  table: TableDef,
  allTables: TableDef[],
  parentTableOverride?: string
): { value: string; label: string }[] {
  const tableKey = formatTableId(table.id);
  const extFks = table.foreignKeys.filter((fk) => formatTableId(fk.targetTable) !== tableKey);
  const drivingKey = parentTableOverride || (extFks[0] ? formatTableId(extFks[0].targetTable) : null);
  const out: { value: string; label: string }[] = [];
  const seen = new Set<string>();
  for (const fk of extFks) {
    const targetFq = formatTableId(fk.targetTable);
    const fkCol = fk.sourceColumns[0] ?? fk.targetTable.name;
    const pDef = allTables.find((t) => formatTableId(t.id) === targetFq || formatSqlTableName(t.id) === targetFq);
    if (!pDef) continue;
    const isDriving =
      drivingKey != null &&
      (targetFq === drivingKey || formatSqlTableName(pDef.id) === drivingKey || pDef.id.name === drivingKey);
    for (const col of pDef.columns) {
      const path = isDriving ? `parent.${col.name}` : `fk.${fkCol}.${col.name}`;
      if (seen.has(path.toLowerCase())) continue;
      seen.add(path.toLowerCase());
      out.push({
        value: path,
        label: `${pDef.id.name}.${col.name} (${isDriving ? 'parent' : `via ${fkCol}`})`,
      });
    }
  }
  return out;
}

export interface TimeSeriesDriftsEditorProps {
  table: TableDef;
  allTables: TableDef[];
  tableConfig: TableConfig;
  canEdit: boolean;
  onUpdate: (next: TimeSeriesDriftConfig[]) => void;
}

export function TimeSeriesDriftsEditor({
  table,
  allTables,
  tableConfig,
  canEdit,
  onUpdate,
}: TimeSeriesDriftsEditorProps) {
  const drifts = tableConfig.timeSeriesDrifts ?? [];
  const numericCols = useMemo(
    () => table.columns.filter((c) => NUMERIC_TYPES.has(c.logicalType)).map((c) => c.name),
    [table]
  );
  const partitionOptions = useMemo(
    () => [
      { value: '', label: 'Auto (driving parent row)' },
      ...table.columns.map((c) => ({ value: c.name, label: `${c.name} (this table)` })),
      ...buildParentPathOptions(table, allTables, tableConfig.parentTable),
    ],
    [table, allTables, tableConfig.parentTable]
  );

  const [editingIdx, setEditingIdx] = useState<number | null>(null);
  const [name, setName] = useState('');
  const [column, setColumn] = useState<string | null>(null);
  const [partitionBy, setPartitionBy] = useState<string>('');
  const [phi, setPhi] = useState<number>(0.85);
  const [driftPerStep, setDriftPerStep] = useState<number | ''>(0);
  const [driftPctPerStep, setDriftPctPerStep] = useState<number | ''>(0);
  const [shockStdDev, setShockStdDev] = useState<number | ''>('');
  const [initialValue, setInitialValue] = useState<number | ''>('');
  const [initialExpression, setInitialExpression] = useState('');

  function resetForm() {
    setEditingIdx(null);
    setName('');
    setColumn(null);
    setPartitionBy('');
    setPhi(0.85);
    setDriftPerStep(0);
    setDriftPctPerStep(0);
    setShockStdDev('');
    setInitialValue('');
    setInitialExpression('');
  }

  function startEdit(idx: number) {
    const d = drifts[idx];
    setEditingIdx(idx);
    setName(d.name ?? '');
    setColumn(d.column);
    setPartitionBy(d.partitionBy ?? '');
    setPhi(d.autocorrelation ?? 0.85);
    setDriftPerStep(d.driftPerStep ?? 0);
    setDriftPctPerStep(d.driftPctPerStep != null ? Math.round(d.driftPctPerStep * 10000) / 100 : 0);
    setShockStdDev(d.shockStdDev ?? '');
    setInitialValue(d.initialValue ?? '');
    setInitialExpression(d.initialExpression ?? '');
  }

  function handleSave() {
    if (!column) return;
    const nextRule: TimeSeriesDriftConfig = {
      name: name.trim() || `${column} drift`,
      column,
      partitionBy: partitionBy.trim() || undefined,
      autocorrelation: Math.round(phi * 100) / 100,
      driftPerStep: driftPerStep === '' || driftPerStep === 0 ? undefined : Number(driftPerStep),
      driftPctPerStep: driftPctPerStep === '' || driftPctPerStep === 0 ? undefined : Number(driftPctPerStep) / 100,
      shockStdDev: shockStdDev === '' ? undefined : Number(shockStdDev),
      initialValue: initialValue === '' ? undefined : Number(initialValue),
      initialExpression: initialExpression.trim() || undefined,
    };
    const updated =
      editingIdx != null ? drifts.map((d, i) => (i === editingIdx ? nextRule : d)) : [...drifts, nextRule];
    onUpdate(updated);
    resetForm();
  }

  return (
    <Stack gap="sm">
      <Text size="xs" c="dimmed">
        Make consecutive rows for each entity evolve smoothly instead of jumping randomly — ideal for balances, MRR,
        prices, and sensor readings. Set smoothness to <strong>1.0</strong> for a pure random walk.
      </Text>

      {withStableKeys(drifts, (d) => `${d.name ?? ''}|${d.column}|${d.autocorrelation ?? ''}`).map(
        ({ item: d, key, index: idx }) => (
          <Card key={key} withBorder p="xs" radius="sm">
            <Group justify="space-between" align="flex-start" wrap="nowrap" gap="xs">
              <Stack gap={3} style={{ minWidth: 0 }}>
                <Group gap="xs" wrap="wrap">
                  <Text size="xs" fw={700}>
                    {d.name || `Drift #${idx + 1}`}
                  </Text>
                  <Badge size="xs" variant="light" color="gray" ff="monospace">
                    {d.column}
                  </Badge>
                  <Badge size="xs" variant="outline" color="gray">
                    {(d.autocorrelation ?? 0.85) >= 0.999
                      ? 'Random Walk'
                      : `AR(1) φ=${(d.autocorrelation ?? 0.85).toFixed(2)}`}
                  </Badge>
                  {d.driftPerStep != null && d.driftPerStep !== 0 && (
                    <Badge size="xs" variant="light" color={d.driftPerStep > 0 ? 'teal' : 'orange'}>
                      {d.driftPerStep > 0 ? '+' : ''}
                      {d.driftPerStep}/step
                    </Badge>
                  )}
                  {d.driftPctPerStep != null && d.driftPctPerStep !== 0 && (
                    <Badge size="xs" variant="light" color={d.driftPctPerStep > 0 ? 'teal' : 'orange'}>
                      {d.driftPctPerStep > 0 ? '+' : ''}
                      {(d.driftPctPerStep * 100).toFixed(1)}%/step
                    </Badge>
                  )}
                </Group>
                <Text size="11px" c="dimmed">
                  Per: {d.partitionBy || 'driving parent'}
                  {d.shockStdDev != null ? ` · noise ±${d.shockStdDev}` : ''}
                  {d.initialExpression
                    ? ` · start ${d.initialExpression}`
                    : d.initialValue != null
                      ? ` · start ${d.initialValue}`
                      : ''}
                </Text>
              </Stack>
              {canEdit && (
                <Group gap={4} wrap="nowrap">
                  <ActionIcon size="sm" variant="subtle" aria-label="Edit drift rule" onClick={() => startEdit(idx)}>
                    <Pencil size={13} />
                  </ActionIcon>
                  <ActionIcon
                    className="sdg-danger-hover"
                    size="sm"
                    variant="subtle"
                    color="gray"
                    aria-label="Delete drift rule"
                    onClick={() => onUpdate(drifts.filter((_, i) => i !== idx))}
                  >
                    <Trash2 size={13} />
                  </ActionIcon>
                </Group>
              )}
            </Group>
          </Card>
        )
      )}

      {canEdit && (
        <Paper withBorder p="xs" radius="sm">
          <Stack gap="xs">
            <Group justify="space-between">
              <Text size="xs" fw={700} c={editingIdx != null ? 'indigo' : undefined}>
                {editingIdx != null ? `Editing Drift #${editingIdx + 1}` : 'Add Time-Series Drift'}
              </Text>
              {editingIdx != null && (
                <Button size="compact-xs" variant="light" color="red" onClick={resetForm}>
                  Cancel Edit
                </Button>
              )}
            </Group>

            <SimpleGrid cols={{ base: 1, sm: 3 }} spacing="xs">
              <TextInput
                size="xs"
                label="Rule Name"
                placeholder="e.g., Monthly MRR growth"
                value={name}
                onChange={(e) => setName(e.currentTarget.value)}
              />
              <Select
                size="xs"
                label="Numeric Column"
                placeholder="Pick column"
                data={numericCols}
                value={column}
                onChange={setColumn}
                searchable
              />
              <Select
                size="xs"
                label="Per Entity (Partition)"
                data={partitionOptions}
                value={partitionBy}
                onChange={(v) => setPartitionBy(v ?? '')}
                searchable
              />
            </SimpleGrid>

            <Stack gap={2}>
              <Group justify="space-between">
                <Text size="xs" c="dimmed">
                  Memory / Smoothness (φ) — Random Walk = 1.00
                </Text>
                <Text size="xs" fw={600}>
                  {phi.toFixed(2)}{' '}
                  {phi >= 0.999
                    ? '(Random Walk)'
                    : phi >= 0.7
                      ? '(Smooth)'
                      : phi <= -0.3
                        ? '(Oscillating)'
                        : '(Mean-Reverting)'}
                </Text>
              </Group>
              <Slider
                size="xs"
                min={-0.95}
                max={1.0}
                step={0.05}
                marks={[
                  { value: 0, label: '0' },
                  { value: 0.8, label: '0.8' },
                  { value: 1.0, label: '1.0' },
                ]}
                mb={14}
                value={phi}
                onChange={setPhi}
              />
            </Stack>

            <SimpleGrid cols={{ base: 1, sm: 3 }} spacing="xs">
              <NumberInput
                size="xs"
                label="Drift per Step (+/-)"
                placeholder="0"
                value={driftPerStep}
                onChange={(v) => setDriftPerStep(v === '' ? '' : Number(v))}
              />
              <NumberInput
                size="xs"
                label="Drift per Step (%)"
                placeholder="e.g. 2"
                suffix="%"
                step={0.5}
                value={driftPctPerStep}
                onChange={(v) => setDriftPctPerStep(v === '' ? '' : Number(v))}
              />
              <NumberInput
                size="xs"
                label="Step Noise Std Dev (opt)"
                placeholder="Auto"
                min={0.001}
                value={shockStdDev}
                onChange={(v) => setShockStdDev(v === '' ? '' : Number(v))}
              />
            </SimpleGrid>

            <SimpleGrid cols={{ base: 1, sm: 2 }} spacing="xs">
              <NumberInput
                size="xs"
                label="Starting Value (opt)"
                placeholder="From column curve"
                value={initialValue}
                onChange={(v) => setInitialValue(v === '' ? '' : Number(v))}
              />
              <TextInput
                size="xs"
                label="Or Starting Formula (opt SpEL)"
                placeholder="#parent['opening_balance']"
                ff="monospace"
                value={initialExpression}
                onChange={(e) => setInitialExpression(e.currentTarget.value)}
              />
            </SimpleGrid>

            {column && (
              <DriftPreviewChart
                columnName={column}
                min={tableConfig.columns?.[column]?.min}
                max={tableConfig.columns?.[column]?.max}
                start={initialValue === '' ? undefined : Number(initialValue)}
                autocorrelation={phi}
                driftPerStep={driftPerStep === '' ? 0 : Number(driftPerStep)}
                driftPctPerStep={driftPctPerStep === '' ? 0 : Number(driftPctPerStep) / 100}
                shockStdDev={shockStdDev === '' ? undefined : Number(shockStdDev)}
              />
            )}

            <Group justify="flex-end" mt={4}>
              <Button size="xs" leftSection={<Plus size={13} />} disabled={!column} onClick={handleSave}>
                {editingIdx != null ? 'Update Drift' : 'Add Drift Rule'}
              </Button>
            </Group>
          </Stack>
        </Paper>
      )}
    </Stack>
  );
}
