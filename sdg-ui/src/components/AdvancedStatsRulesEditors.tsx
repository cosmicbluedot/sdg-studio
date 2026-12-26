import {
  ActionIcon,
  Badge,
  Button,
  Card,
  Group,
  MultiSelect,
  Paper,
  SimpleGrid,
  Slider,
  Stack,
  Switch,
  Text,
  TextInput,
} from '@mantine/core';
import { Pencil, Plus, Trash2 } from 'lucide-react';
import { useMemo, useState } from 'react';
import type { NullGroupConfig, TableConfig, TableDef } from '../types';
import { withStableKeys } from '../utils/listKeys';
import { VisualConditionBuilder } from './VisualConditionBuilder';

export { CategoricalDependenciesEditor } from './rules/CategoricalDependenciesEditor';
export { TimeSeriesDriftsEditor } from './rules/TimeSeriesDriftsEditor';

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
