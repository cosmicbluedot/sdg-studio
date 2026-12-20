import { useMemo, useState } from 'react';
import {
  ActionIcon,
  Badge,
  Button,
  Card,
  Group,
  MultiSelect,
  NumberInput,
  Paper,
  Select,
  SimpleGrid,
  Slider,
  Stack,
  Switch,
  Text,
  TextInput,
} from '@mantine/core';
import { Pencil, Plus, Trash2 } from 'lucide-react';
import {
  formatSqlTableName,
  formatTableId,
  type CategoricalDependencyConfig,
  type NullGroupConfig,
  type TableConfig,
  type TableDef,
  type TimeSeriesDriftConfig,
  type WeightedValue,
} from '../types';
import { VisualConditionBuilder } from './VisualConditionBuilder';
import { DriftPreviewChart } from './CurvePreviewChart';
import { useStableRowIds, withStableKeys } from '../utils/listKeys';

const NUMERIC_TYPES = new Set(['INTEGER', 'BIGINT', 'DECIMAL', 'DOUBLE']);

function buildParentPathOptions(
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

/* -------------------------------------------------------------------------- */
/* 1. Blank Together (Correlated Nullability)                                 */
/* -------------------------------------------------------------------------- */

interface NullGroupsEditorProps {
  table: TableDef;
  tableConfig: TableConfig;
  canEdit: boolean;
  onUpdate: (next: NullGroupConfig[]) => void;
}

export function NullGroupsEditor({ table, tableConfig, canEdit, onUpdate }: NullGroupsEditorProps) {
  const groups = tableConfig.nullGroups ?? [];
  const nullableCols = useMemo(() => table.columns.filter((c) => c.nullable).map((c) => c.name), [table]);
  const allColNames = useMemo(() => table.columns.map((c) => c.name), [table]);

  const [editingIdx, setEditingIdx] = useState<number | null>(null);
  const [name, setName] = useState('');
  const [columns, setColumns] = useState<string[]>([]);
  const [when, setWhen] = useState('');
  const [nullRatePct, setNullRatePct] = useState<number>(30);
  const [inverseWhenFalse, setInverseWhenFalse] = useState(true);

  function resetForm() {
    setEditingIdx(null);
    setName('');
    setColumns([]);
    setWhen('');
    setNullRatePct(30);
    setInverseWhenFalse(true);
  }

  function startEdit(idx: number) {
    const g = groups[idx];
    setEditingIdx(idx);
    setName(g.name ?? '');
    setColumns([...(g.columns ?? [])]);
    setWhen(g.when ?? '');
    setNullRatePct(Math.round((g.nullRate ?? (g.when ? 1.0 : 0.3)) * 100));
    setInverseWhenFalse(g.inverseWhenFalse !== false);
  }

  function handleSave() {
    if (columns.length < 2) return;
    const trimmedWhen = when.trim();
    const nextRule: NullGroupConfig = {
      name: name.trim() || `${columns.join(' + ')} blank together`,
      columns,
      when: trimmedWhen || undefined,
      nullRate: trimmedWhen && nullRatePct === 100 ? undefined : Math.round(nullRatePct) / 100,
      inverseWhenFalse: trimmedWhen ? inverseWhenFalse : undefined,
    };
    const updated =
      editingIdx != null ? groups.map((g, i) => (i === editingIdx ? nextRule : g)) : [...groups, nextRule];
    onUpdate(updated);
    resetForm();
  }

  return (
    <Stack gap="sm">
      <Text size="xs" c="dimmed">
        Keep optional columns either <strong>all blank (NULL) together</strong> or <strong>all filled together</strong>—
        either at a fixed chance or whenever a condition holds (e.g., shipping fields blank when{' '}
        <Text span ff="monospace">
          status = PENDING
        </Text>
        ).
      </Text>

      {withStableKeys(groups, (g) => `${g.name ?? ''}|${g.columns.join(',')}|${g.when ?? ''}`).map(
        ({ item: g, key, index: idx }) => (
          <Card key={key} withBorder p="xs" radius="sm">
            <Group justify="space-between" align="flex-start" wrap="nowrap" gap="xs">
              <Stack gap={3} style={{ minWidth: 0 }}>
                <Group gap="xs" wrap="wrap">
                  <Text size="xs" fw={700}>
                    {g.name || `Blank Together #${idx + 1}`}
                  </Text>
                  <Badge size="xs" variant="light" color="gray">
                    {Math.round((g.nullRate ?? (g.when ? 1 : 0.3)) * 100)}% blank
                  </Badge>
                  {g.when && (
                    <Badge size="xs" variant="outline" color="indigo" ff="monospace">
                      {g.when}
                    </Badge>
                  )}
                </Group>
                <Text size="11px" c="dimmed">
                  Columns: {g.columns.join(', ')}
                  {g.when && g.inverseWhenFalse !== false ? ' (required when condition is false)' : ''}
                </Text>
              </Stack>
              {canEdit && (
                <Group gap={4} wrap="nowrap">
                  <ActionIcon
                    size="sm"
                    variant="subtle"
                    aria-label="Edit blank-together group"
                    onClick={() => startEdit(idx)}
                  >
                    <Pencil size={13} />
                  </ActionIcon>
                  <ActionIcon
                    className="sdg-danger-hover"
                    size="sm"
                    variant="subtle"
                    color="gray"
                    aria-label="Delete blank-together group"
                    onClick={() => onUpdate(groups.filter((_, i) => i !== idx))}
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
                {editingIdx != null ? `Editing Group #${editingIdx + 1}` : 'Add Blank-Together Group'}
              </Text>
              {editingIdx != null && (
                <Button size="compact-xs" variant="light" color="red" onClick={resetForm}>
                  Cancel Edit
                </Button>
              )}
            </Group>

            <SimpleGrid cols={{ base: 1, sm: 2 }} spacing="xs">
              <TextInput
                size="xs"
                label="Rule Name"
                placeholder="e.g., Unshipped order fields"
                value={name}
                onChange={(e) => setName(e.currentTarget.value)}
              />
              <MultiSelect
                size="xs"
                label="Nullable Columns (pick 2+)"
                placeholder="Pick optional columns"
                data={nullableCols}
                value={columns}
                onChange={setColumns}
                searchable
              />
            </SimpleGrid>

            <VisualConditionBuilder
              variable="row"
              columns={allColNames}
              value={when}
              onChange={(nextWhen) => {
                const hadWhen = when.trim().length > 0;
                const hasWhen = nextWhen.trim().length > 0;
                setWhen(nextWhen);
                if (!hadWhen && hasWhen && nullRatePct === 30) setNullRatePct(100);
                if (hadWhen && !hasWhen && nullRatePct === 100) setNullRatePct(30);
              }}
              label="Optional Condition (leave blank to apply randomly to every row)"
              placeholderValue="e.g. PENDING"
            />

            <Stack gap={2}>
              <Group justify="space-between">
                <Text size="xs" c="dimmed">
                  {when.trim() ? 'Chance all are blank when condition matches' : 'Chance all are blank on each row'}
                </Text>
                <Text size="xs" fw={600}>
                  {nullRatePct}%
                </Text>
              </Group>
              <Slider size="xs" min={0} max={100} step={5} value={nullRatePct} onChange={setNullRatePct} />
            </Stack>

            <Group justify="space-between" mt={4}>
              {when.trim() ? (
                <Switch
                  size="xs"
                  label="Require all filled when condition is false"
                  checked={inverseWhenFalse}
                  onChange={(e) => setInverseWhenFalse(e.currentTarget.checked)}
                />
              ) : (
                <span />
              )}
              <Button size="xs" leftSection={<Plus size={13} />} disabled={columns.length < 2} onClick={handleSave}>
                {editingIdx != null ? 'Update Group' : 'Add Blank Group'}
              </Button>
            </Group>
          </Stack>
        </Paper>
      )}
    </Stack>
  );
}

/* -------------------------------------------------------------------------- */
/* 2. Time-Series Drift (AR(1) / Random Walk)                                 */
/* -------------------------------------------------------------------------- */

interface TimeSeriesDriftsEditorProps {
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

/* -------------------------------------------------------------------------- */
/* 3. Conditional Categories (Joint CPT)                                      */
/* -------------------------------------------------------------------------- */

interface CptRowDraft {
  key: string;
  weightsText: string;
}

function parseWeightsText(text: string): WeightedValue[] {
  const out: WeightedValue[] = [];
  for (const part of text.split(',')) {
    const trimmed = part.trim();
    if (!trimmed) continue;
    const colon = trimmed.lastIndexOf(':');
    if (colon > 0) {
      const val = trimmed.slice(0, colon).trim();
      const w = Math.max(1, Math.round(Number(trimmed.slice(colon + 1).trim()) || 1));
      if (val) out.push({ value: val, weight: w });
    } else {
      out.push({ value: trimmed, weight: 1 });
    }
  }
  return out;
}

function formatWeightsText(list: WeightedValue[]): string {
  return (list ?? []).map((wv) => `${wv.value}:${wv.weight}`).join(', ');
}

interface CategoricalDependenciesEditorProps {
  table: TableDef;
  allTables: TableDef[];
  tableConfig: TableConfig;
  canEdit: boolean;
  onUpdate: (next: CategoricalDependencyConfig[]) => void;
}

export function CategoricalDependenciesEditor({
  table,
  allTables,
  tableConfig,
  canEdit,
  onUpdate,
}: CategoricalDependenciesEditorProps) {
  const deps = tableConfig.categoricalDependencies ?? [];
  const givenOptions = useMemo(
    () => [
      ...table.columns.map((c) => ({ value: c.name, label: c.name })),
      ...buildParentPathOptions(table, allTables, tableConfig.parentTable),
    ],
    [table, allTables, tableConfig.parentTable]
  );
  const localCols = useMemo(() => table.columns.map((c) => c.name), [table]);

  const [editingIdx, setEditingIdx] = useState<number | null>(null);
  const [name, setName] = useState('');
  const [givenColumns, setGivenColumns] = useState<string[]>([]);
  const [targetColumn, setTargetColumn] = useState<string | null>(null);
  const [rows, setRows] = useState<CptRowDraft[]>([
    { key: '', weightsText: '' },
    { key: '*', weightsText: '' },
  ]);
  const cptRowIds = useStableRowIds(rows.length, 'cpt-row');

  function resetForm() {
    setEditingIdx(null);
    setName('');
    setGivenColumns([]);
    setTargetColumn(null);
    setRows([
      { key: '', weightsText: '' },
      { key: '*', weightsText: '' },
    ]);
  }

  function startEdit(idx: number) {
    const d = deps[idx];
    setEditingIdx(idx);
    setName(d.name ?? '');
    setGivenColumns([...(d.givenColumns ?? [])]);
    setTargetColumn(d.targetColumn);
    const entries = Object.entries(d.distributions ?? {});
    setRows(
      entries.length > 0
        ? entries.map(([k, list]) => ({ key: k, weightsText: formatWeightsText(list) }))
        : [{ key: '*', weightsText: '' }]
    );
  }

  const compiledDistributions = useMemo(() => {
    const map: Record<string, WeightedValue[]> = {};
    for (const r of rows) {
      const k = r.key.trim();
      const parsed = parseWeightsText(r.weightsText);
      if (k && parsed.length > 0) map[k] = parsed;
    }
    return map;
  }, [rows]);

  const canSave =
    givenColumns.length > 0 &&
    Boolean(targetColumn) &&
    !givenColumns.includes(targetColumn ?? '') &&
    Object.keys(compiledDistributions).length > 0;

  function handleSave() {
    if (!canSave || !targetColumn) return;
    const nextRule: CategoricalDependencyConfig = {
      name: name.trim() || `${givenColumns.join(' + ')} → ${targetColumn}`,
      givenColumns,
      targetColumn,
      distributions: compiledDistributions,
    };
    const updated = editingIdx != null ? deps.map((d, i) => (i === editingIdx ? nextRule : d)) : [...deps, nextRule];
    onUpdate(updated);
    resetForm();
  }

  return (
    <Stack gap="sm">
      <Text size="xs" c="dimmed">
        Pick weighted category outcomes based on one or more other columns (on this table or a parent table). Join
        multiple input values with{' '}
        <Text span ff="monospace">
          |
        </Text>{' '}
        (e.g.,{' '}
        <Text span ff="monospace">
          US|ENTERPRISE
        </Text>
        ), and use{' '}
        <Text span ff="monospace">
          *
        </Text>{' '}
        as a fallback.
      </Text>

      {withStableKeys(deps, (d) => `${d.name ?? ''}|${d.givenColumns.join(',')}|${d.targetColumn}`).map(
        ({ item: d, key, index: idx }) => (
          <Card key={key} withBorder p="xs" radius="sm">
            <Group justify="space-between" align="flex-start" wrap="nowrap" gap="xs">
              <Stack gap={3} style={{ minWidth: 0 }}>
                <Group gap="xs" wrap="wrap">
                  <Text size="xs" fw={700}>
                    {d.name || `Conditional Category #${idx + 1}`}
                  </Text>
                  <Badge size="xs" variant="light" color="gray">
                    {d.givenColumns.join(' + ')} → {d.targetColumn}
                  </Badge>
                  <Badge size="xs" variant="outline" color="gray">
                    {Object.keys(d.distributions ?? {}).length} cases
                  </Badge>
                </Group>
                <Group gap={4} wrap="wrap">
                  {Object.entries(d.distributions ?? {})
                    .slice(0, 4)
                    .map(([k, list]) => (
                      <Text key={k} size="11px" c="dimmed" ff="monospace">
                        {k} ⇒ {formatWeightsText(list)}
                      </Text>
                    ))}
                </Group>
              </Stack>
              {canEdit && (
                <Group gap={4} wrap="nowrap">
                  <ActionIcon
                    size="sm"
                    variant="subtle"
                    aria-label="Edit conditional category"
                    onClick={() => startEdit(idx)}
                  >
                    <Pencil size={13} />
                  </ActionIcon>
                  <ActionIcon
                    className="sdg-danger-hover"
                    size="sm"
                    variant="subtle"
                    color="gray"
                    aria-label="Delete conditional category"
                    onClick={() => onUpdate(deps.filter((_, i) => i !== idx))}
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
                {editingIdx != null ? `Editing Rule #${editingIdx + 1}` : 'Add Conditional Category Table'}
              </Text>
              {editingIdx != null && (
                <Button size="compact-xs" variant="light" color="red" onClick={resetForm}>
                  Cancel Edit
                </Button>
              )}
            </Group>

            <TextInput
              size="xs"
              label="Rule Name"
              placeholder="e.g., Plan tier drives billing cycle"
              value={name}
              onChange={(e) => setName(e.currentTarget.value)}
            />

            <SimpleGrid cols={{ base: 1, sm: 2 }} spacing="xs">
              <MultiSelect
                size="xs"
                label="Given Columns (inputs, in order)"
                placeholder="Pick 1+ columns (incl. parent.*)"
                data={givenOptions}
                value={givenColumns}
                onChange={(vals) => {
                  setGivenColumns(vals);
                  if (targetColumn && vals.includes(targetColumn)) setTargetColumn(null);
                }}
                searchable
              />
              <Select
                size="xs"
                label="Target Column (output)"
                placeholder="Pick column to populate"
                data={localCols.filter((c) => !givenColumns.includes(c))}
                value={targetColumn}
                onChange={setTargetColumn}
                searchable
              />
            </SimpleGrid>

            <Stack gap={6}>
              <Text size="11px" fw={600} c="dimmed">
                Weighted Outcomes ({givenColumns.length > 0 ? givenColumns.join(' | ') : 'val1 | val2'} → VALUE:weight,
                …)
              </Text>
              {rows.map((r, idx) => (
                <Group key={cptRowIds.ids[idx]} gap="xs" wrap="nowrap" align="center">
                  <TextInput
                    size="xs"
                    w={175}
                    ff="monospace"
                    placeholder={
                      idx === rows.length - 1 ? '*' : givenColumns.map((g) => g.toUpperCase()).join('|') || 'US|PRO'
                    }
                    value={r.key}
                    onChange={(e) =>
                      setRows((prev) =>
                        prev.map((item, i) => (i === idx ? { ...item, key: e.currentTarget.value } : item))
                      )
                    }
                  />
                  <Text size="xs" c="dimmed">
                    →
                  </Text>
                  <TextInput
                    size="xs"
                    style={{ flex: 1 }}
                    ff="monospace"
                    placeholder="ANNUAL:90, MONTHLY:10"
                    value={r.weightsText}
                    onChange={(e) =>
                      setRows((prev) =>
                        prev.map((item, i) => (i === idx ? { ...item, weightsText: e.currentTarget.value } : item))
                      )
                    }
                  />
                  <ActionIcon
                    className="sdg-danger-hover"
                    size="sm"
                    variant="subtle"
                    color="gray"
                    aria-label={`Remove CPT row ${idx + 1}`}
                    disabled={rows.length <= 1}
                    onClick={() => {
                      cptRowIds.removeAt(idx);
                      setRows((prev) => prev.filter((_, i) => i !== idx));
                    }}
                  >
                    <Trash2 size={12} />
                  </ActionIcon>
                </Group>
              ))}
              <Button
                size="compact-xs"
                variant="subtle"
                w="fit-content"
                leftSection={<Plus size={12} />}
                onClick={() => setRows((prev) => [...prev, { key: '', weightsText: '' }])}
              >
                Add Case Row
              </Button>
            </Stack>

            <Group justify="flex-end" mt={4}>
              <Button size="xs" leftSection={<Plus size={13} />} disabled={!canSave} onClick={handleSave}>
                {editingIdx != null ? 'Update Rule' : 'Add Conditional Category'}
              </Button>
            </Group>
          </Stack>
        </Paper>
      )}
    </Stack>
  );
}
