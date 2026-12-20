import { useMemo, useState } from 'react';
import {
  ActionIcon,
  Badge,
  Button,
  Card,
  Group,
  MultiSelect,
  Paper,
  Select,
  SimpleGrid,
  Slider,
  Stack,
  Switch,
  Text,
  TextInput,
  Tooltip,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { Pencil, Plus, Trash2, Wrench } from 'lucide-react';
import { api } from '../api';
import type {
  ColumnRuleConfig,
  CorrelationPairConfig,
  LinkedColumnsConfig,
  ProjectConfig,
  TableConfig,
  TableDef,
} from '../types';
import { formatSqlTableName, formatTableId } from '../types';
import { ScatterPreviewChart } from './CurvePreviewChart';
import { RuleExamplePopover } from './RuleExamplePopover';
import { withStableKeys } from '../utils/listKeys';

const ELIGIBLE_TYPES = new Set(['INTEGER', 'BIGINT', 'DECIMAL', 'DOUBLE', 'DATE', 'TIMESTAMP']);

interface LinkedColumnsEditorProps {
  table: TableDef;
  allTables: TableDef[];
  projectConfig?: ProjectConfig;
  tableConfig: TableConfig;
  canEdit: boolean;
  onUpdate: (next: LinkedColumnsConfig[]) => void;
}

interface ParentOption {
  value: string;
  label: string;
  rule?: ColumnRuleConfig;
}

/**
 * Plain-English editor for same-table and cross-table Linked Columns (Conditional Gaussian Copula).
 */
export function LinkedColumnsEditor({
  table,
  allTables,
  projectConfig,
  tableConfig,
  canEdit,
  onUpdate,
}: LinkedColumnsEditorProps) {
  const groups = tableConfig.linkedColumns ?? [];
  const tableKey = formatTableId(table.id);

  const localEligible = useMemo(
    () => table.columns.filter((c) => ELIGIBLE_TYPES.has(c.logicalType)).map((c) => c.name),
    [table]
  );

  const parentOptions = useMemo<ParentOption[]>(() => {
    const out: ParentOption[] = [];
    const seen = new Set<string>();
    const extFks = table.foreignKeys.filter((fk) => formatTableId(fk.targetTable) !== tableKey);
    const drivingKey = tableConfig.parentTable || (extFks[0] ? formatTableId(extFks[0].targetTable) : null);

    for (const fk of extFks) {
      const targetFq = formatTableId(fk.targetTable);
      const fkCol = fk.sourceColumns[0] ?? fk.targetTable.name;
      const pDef = allTables.find((t) => formatTableId(t.id) === targetFq || formatSqlTableName(t.id) === targetFq);
      if (!pDef) continue;
      const isDriving =
        drivingKey != null &&
        (targetFq === drivingKey || formatSqlTableName(pDef.id) === drivingKey || pDef.id.name === drivingKey);
      const pCfg =
        projectConfig?.tables?.[targetFq] ??
        projectConfig?.tables?.[formatSqlTableName(pDef.id)] ??
        projectConfig?.tables?.[pDef.id.name];

      for (const col of pDef.columns) {
        if (!ELIGIBLE_TYPES.has(col.logicalType)) continue;
        const path = isDriving ? `parent.${col.name}` : `fk.${fkCol}.${col.name}`;
        if (seen.has(path.toLowerCase())) continue;
        seen.add(path.toLowerCase());
        out.push({
          value: path,
          label: `${pDef.id.name}.${col.name} (${isDriving ? 'parent' : `via ${fkCol}`})`,
          rule: pCfg?.columns?.[col.name],
        });
      }
    }
    return out;
  }, [table, allTables, tableKey, tableConfig.parentTable, projectConfig]);

  const hasParents = parentOptions.length > 0;

  const [editingIdx, setEditingIdx] = useState<number | null>(null);
  const [name, setName] = useState('');
  const [selectedCols, setSelectedCols] = useState<string[]>([]);
  const [selectedParents, setSelectedParents] = useState<string[]>([]);
  const [pairs, setPairs] = useState<CorrelationPairConfig[]>([]);
  const [consistency, setConsistency] = useState<number>(0);
  const [tailDf, setTailDf] = useState<string>('gaussian');
  const [autoRepair, setAutoRepair] = useState<boolean>(false);
  const [pairA, setPairA] = useState<string | null>(null);
  const [pairB, setPairB] = useState<string | null>(null);
  const [repairing, setRepairing] = useState(false);

  const allSelectedVars = useMemo(
    () => [
      ...selectedCols.map((c) => ({ value: c, label: c })),
      ...selectedParents.map((p) => {
        const found = parentOptions.find((o) => o.value === p);
        return { value: p, label: found ? found.label : p };
      }),
    ],
    [selectedCols, selectedParents, parentOptions]
  );

  function resetForm() {
    setEditingIdx(null);
    setName('');
    setSelectedCols([]);
    setSelectedParents([]);
    setPairs([]);
    setConsistency(0);
    setTailDf('gaussian');
    setAutoRepair(false);
    setPairA(null);
    setPairB(null);
  }

  function startEdit(idx: number) {
    const g = groups[idx];
    setEditingIdx(idx);
    setName(g.name ?? '');
    setSelectedCols([...(g.columns ?? [])]);
    setSelectedParents([...(g.parentColumns ?? [])]);
    setPairs((g.correlations ?? []).map((p) => ({ ...p })));
    setConsistency(Math.round((g.withinParentConsistency ?? 0) * 100));
    setTailDf(
      g.tailDegreesOfFreedom != null && g.tailDegreesOfFreedom > 2 ? String(g.tailDegreesOfFreedom) : 'gaussian'
    );
    setAutoRepair(Boolean(g.autoRepairMatrix));
  }

  function handleAddPair() {
    if (!pairA || !pairB || pairA === pairB) return;
    const exists = pairs.some(
      (p) => (p.columnA === pairA && p.columnB === pairB) || (p.columnA === pairB && p.columnB === pairA)
    );
    if (exists) return;
    setPairs((prev) => [...prev, { columnA: pairA, columnB: pairB, r: 0.6 }]);
    setPairA(null);
    setPairB(null);
  }

  async function handleAutoRepair() {
    const vars = [...selectedCols, ...selectedParents];
    if (vars.length < 3 || pairs.length === 0) return;
    setRepairing(true);
    try {
      const res = await api.repairCorrelationMatrix(vars, pairs);
      if (res.wasModified) {
        setPairs(res.correlations);
        notifications.show({
          color: 'teal',
          title: 'Correlations adjusted',
          message: `Projected to nearest valid matrix (max change ±${res.maxDelta}).`,
        });
      } else {
        notifications.show({
          color: 'indigo',
          title: 'Already valid',
          message: 'Your correlation values are already mathematically consistent.',
        });
      }
    } catch (e) {
      notifications.show({ color: 'red', title: 'Repair failed', message: String(e) });
    } finally {
      setRepairing(false);
    }
  }

  function handleSaveGroup() {
    if (selectedCols.length === 0) return;
    const parsedDf = tailDf === 'gaussian' ? undefined : Number(tailDf);
    const nextGroup: LinkedColumnsConfig = {
      name: name.trim() || `${selectedCols.join(' + ')}`,
      columns: selectedCols,
      parentColumns: selectedParents.length > 0 ? selectedParents : undefined,
      correlations: pairs,
      withinParentConsistency: consistency > 0 ? consistency / 100 : undefined,
      tailDegreesOfFreedom: parsedDf != null && Number.isFinite(parsedDf) && parsedDf > 2 ? parsedDf : undefined,
      autoRepairMatrix: autoRepair || undefined,
    };
    const updated =
      editingIdx != null ? groups.map((g, i) => (i === editingIdx ? nextGroup : g)) : [...groups, nextGroup];
    onUpdate(updated);
    resetForm();
  }

  function resolveRuleForVar(v: string): ColumnRuleConfig | undefined {
    const local = tableConfig.columns?.[v];
    if (local) return local;
    return parentOptions.find((o) => o.value === v)?.rule;
  }

  const canSave = selectedCols.length > 0 && (selectedCols.length + selectedParents.length >= 2 || consistency > 0);

  return (
    <Stack gap="sm">
      <Text size="xs" c="dimmed">
        Keep numeric or date columns moving together realistically — inside this table or influenced by a parent table —
        while keeping each column&apos;s own curve shape.
      </Text>

      {withStableKeys(groups, (g) => `${g.name ?? ''}|${g.columns.join(',')}`).map(({ item: g, key, index: idx }) => (
        <Card key={key} withBorder p="xs" radius="sm">
          <Group justify="space-between" align="flex-start" wrap="nowrap" gap="xs">
            <Stack gap={4} style={{ minWidth: 0 }}>
              <Group gap="xs" wrap="wrap">
                <Text size="xs" fw={700}>
                  {g.name || `Linked Columns #${idx + 1}`}
                </Text>
                {(g.withinParentConsistency ?? 0) > 0 && (
                  <Badge size="xs" color="teal" variant="light">
                    Repeat consistency {Math.round((g.withinParentConsistency ?? 0) * 100)}%
                  </Badge>
                )}
                {g.tailDegreesOfFreedom != null && g.tailDegreesOfFreedom > 2 && (
                  <Badge size="xs" color="gray" variant="light">
                    Crash Tails (Student-t df={g.tailDegreesOfFreedom})
                  </Badge>
                )}
              </Group>
              <Group gap={4} wrap="wrap">
                {withStableKeys(g.correlations ?? [], (p) => `${p.columnA}:${p.columnB}`).map(
                  ({ item: p, key: pKey }) => (
                    <Badge
                      key={pKey}
                      size="xs"
                      variant="outline"
                      color={p.r >= 0.2 ? 'teal' : p.r <= -0.2 ? 'orange' : 'gray'}
                    >
                      {p.columnA} ↔ {p.columnB}: {p.r >= 0 ? '+' : ''}
                      {p.r.toFixed(2)}
                    </Badge>
                  )
                )}
                {(g.correlations ?? []).length === 0 && (
                  <Text size="11px" c="dimmed">
                    Columns: {g.columns.join(', ')}
                  </Text>
                )}
              </Group>
            </Stack>
            {canEdit && (
              <Group gap={4} wrap="nowrap">
                <ActionIcon size="sm" variant="subtle" aria-label="Edit linked columns" onClick={() => startEdit(idx)}>
                  <Pencil size={13} />
                </ActionIcon>
                <ActionIcon
                  className="sdg-danger-hover"
                  size="sm"
                  variant="subtle"
                  color="gray"
                  aria-label="Delete linked columns"
                  onClick={() => onUpdate(groups.filter((_, i) => i !== idx))}
                >
                  <Trash2 size={13} />
                </ActionIcon>
              </Group>
            )}
          </Group>
        </Card>
      ))}

      {canEdit && (
        <Paper withBorder p="xs" radius="sm">
          <Stack gap="xs">
            <Group justify="space-between">
              <Text size="xs" fw={700} c={editingIdx != null ? 'indigo' : undefined}>
                {editingIdx != null ? `Editing Group #${editingIdx + 1}` : 'Add Linked Columns Group'}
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
              placeholder="e.g., Credit Score vs Interest Rate"
              value={name}
              onChange={(e) => setName(e.currentTarget.value)}
            />

            <SimpleGrid cols={{ base: 1, sm: hasParents ? 2 : 1 }} spacing="xs">
              <MultiSelect
                size="xs"
                label="Columns on This Table"
                placeholder="Pick numeric/date columns"
                data={localEligible}
                value={selectedCols}
                onChange={(vals) => {
                  setSelectedCols(vals);
                  const allowed = new Set([...vals, ...selectedParents]);
                  setPairs((prev) => prev.filter((p) => allowed.has(p.columnA) && allowed.has(p.columnB)));
                  // Auto-seed the first pair when user picks 2 columns
                  if (vals.length === 2 && selectedParents.length === 0 && pairs.length === 0) {
                    setPairs([{ columnA: vals[0], columnB: vals[1], r: 0.65 }]);
                  }
                }}
                searchable
              />
              {hasParents && (
                <MultiSelect
                  size="xs"
                  label="Parent Columns (optional)"
                  placeholder="Link to parent table curve"
                  data={parentOptions.map((o) => ({ value: o.value, label: o.label }))}
                  value={selectedParents}
                  onChange={(vals) => {
                    setSelectedParents(vals);
                    const allowed = new Set([...selectedCols, ...vals]);
                    setPairs((prev) => prev.filter((p) => allowed.has(p.columnA) && allowed.has(p.columnB)));
                    if (selectedCols.length === 1 && vals.length === 1 && pairs.length === 0) {
                      setPairs([{ columnA: vals[0], columnB: selectedCols[0], r: 0.65 }]);
                    }
                  }}
                  searchable
                />
              )}
            </SimpleGrid>

            {allSelectedVars.length >= 2 && (
              <Stack gap="xs">
                <Group justify="space-between">
                  <Text size="11px" fw={600} c="dimmed">
                    How Strongly Should They Move Together?
                  </Text>
                  {allSelectedVars.length >= 3 && pairs.length >= 2 && (
                    <Tooltip label="Check & project onto the nearest valid mathematical correlation matrix">
                      <Button
                        size="compact-xs"
                        variant="subtle"
                        leftSection={<Wrench size={11} />}
                        loading={repairing}
                        onClick={handleAutoRepair}
                      >
                        Check &amp; Repair Matrix
                      </Button>
                    </Tooltip>
                  )}
                </Group>

                {pairs.map((p, idx) => (
                  <Paper key={`${p.columnA}-${p.columnB}`} withBorder p="xs" radius="xs">
                    <Stack gap={4}>
                      <Group justify="space-between" wrap="nowrap">
                        <Text size="xs" fw={600}>
                          {p.columnA} ↔ {p.columnB}
                        </Text>
                        <Group gap="xs">
                          <Badge
                            size="xs"
                            variant="light"
                            color={p.r >= 0.2 ? 'teal' : p.r <= -0.2 ? 'orange' : 'gray'}
                          >
                            {p.r >= 0.65
                              ? 'Strong Together'
                              : p.r >= 0.2
                                ? 'Moderate Together'
                                : p.r <= -0.65
                                  ? 'Strong Opposite'
                                  : p.r <= -0.2
                                    ? 'Moderate Opposite'
                                    : 'Independent'}{' '}
                            ({p.r >= 0 ? '+' : ''}
                            {p.r.toFixed(2)})
                          </Badge>
                          <ActionIcon
                            className="sdg-danger-hover"
                            size="xs"
                            variant="subtle"
                            color="gray"
                            aria-label="Remove correlation pair"
                            onClick={() => setPairs((prev) => prev.filter((_, i) => i !== idx))}
                          >
                            <Trash2 size={12} />
                          </ActionIcon>
                        </Group>
                      </Group>
                      <Slider
                        size="xs"
                        min={-0.95}
                        max={0.95}
                        step={0.05}
                        marks={[
                          { value: -0.9, label: 'Opposite' },
                          { value: 0, label: '0' },
                          { value: 0.9, label: 'Together' },
                        ]}
                        mb={14}
                        value={p.r}
                        onChange={(v) =>
                          setPairs((prev) => prev.map((item, i) => (i === idx ? { ...item, r: v } : item)))
                        }
                      />
                    </Stack>
                  </Paper>
                ))}

                <Group gap="xs" align="flex-end">
                  <Select
                    size="xs"
                    placeholder="Column A"
                    style={{ flex: 1 }}
                    data={allSelectedVars}
                    value={pairA}
                    onChange={setPairA}
                  />
                  <Select
                    size="xs"
                    placeholder="Column B"
                    style={{ flex: 1 }}
                    data={allSelectedVars.filter((v) => v.value !== pairA)}
                    value={pairB}
                    onChange={setPairB}
                  />
                  <Button
                    size="xs"
                    variant="light"
                    leftSection={<Plus size={12} />}
                    disabled={!pairA || !pairB || pairA === pairB}
                    onClick={handleAddPair}
                  >
                    Add Pair
                  </Button>
                </Group>

                {pairs.length > 0 && (
                  <SimpleGrid cols={{ base: 1, sm: Math.min(2, pairs.length) }} spacing="xs">
                    {pairs.slice(0, 2).map((p) => (
                      <ScatterPreviewChart
                        key={`sc-${p.columnA}-${p.columnB}`}
                        labelX={p.columnA}
                        labelY={p.columnB}
                        ruleX={resolveRuleForVar(p.columnA)}
                        ruleY={resolveRuleForVar(p.columnB)}
                        r={p.r}
                        tailDegreesOfFreedom={tailDf === 'gaussian' ? undefined : Number(tailDf)}
                      />
                    ))}
                  </SimpleGrid>
                )}
              </Stack>
            )}

            {hasParents && (
              <Stack gap={2} mt={4}>
                <Group justify="space-between">
                  <Text size="xs" c="dimmed">
                    Repeat-Parent / Sibling Consistency (optional)
                  </Text>
                  <Text size="xs" fw={600}>
                    {consistency}%
                  </Text>
                </Group>
                <Slider size="xs" min={0} max={95} step={5} value={consistency} onChange={setConsistency} />
              </Stack>
            )}

            <Select
              size="xs"
              label={
                <Group gap={6} display="inline-flex">
                  <span>Extreme Tail Behavior (Joint Crashes / Spikes)</span>
                  <RuleExamplePopover ruleId="student-t-tails" />
                </Group>
              }
              description="Student-t makes extreme highs and lows happen together more often than a standard Gaussian copula"
              data={[
                { value: 'gaussian', label: 'Gaussian (Standard) — calm extremes' },
                { value: '6', label: 'Moderate Crisis Tails (df = 6)' },
                { value: '3', label: 'Heavy Crash Tails (df = 3)' },
                { value: '2.5', label: 'Extreme Tails (df = 2.5)' },
                ...(!['gaussian', '6', '3', '2.5'].includes(tailDf)
                  ? [{ value: tailDf, label: `Custom Student-t (df = ${tailDf})` }]
                  : []),
              ]}
              value={tailDf}
              onChange={(v) => setTailDf(v ?? 'gaussian')}
            />

            <Group justify="space-between" mt="xs">
              <Switch
                size="xs"
                label="Auto-adjust conflicting 3+ column triangles"
                checked={autoRepair}
                onChange={(e) => setAutoRepair(e.currentTarget.checked)}
              />
              <Button size="xs" leftSection={<Plus size={13} />} disabled={!canSave} onClick={handleSaveGroup}>
                {editingIdx != null ? 'Update Group' : 'Add Linked Group'}
              </Button>
            </Group>
          </Stack>
        </Paper>
      )}
    </Stack>
  );
}
