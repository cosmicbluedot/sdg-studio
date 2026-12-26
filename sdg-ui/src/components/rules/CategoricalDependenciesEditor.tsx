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
  Stack,
  Text,
  TextInput,
} from '@mantine/core';
import { Pencil, Plus, Trash2 } from 'lucide-react';
import { useMemo, useState } from 'react';
import type { CategoricalDependencyConfig, TableConfig, TableDef, WeightedValue } from '../../types';
import { useStableRowIds, withStableKeys } from '../../utils/listKeys';
import { buildParentPathOptions } from './TimeSeriesDriftsEditor';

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

export interface CategoricalDependenciesEditorProps {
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
