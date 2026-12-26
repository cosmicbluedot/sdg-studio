import {
  ActionIcon,
  Badge,
  Button,
  Card,
  Code,
  Group,
  NumberInput,
  Select,
  SimpleGrid,
  Stack,
  Text,
  TextInput,
} from '@mantine/core';
import { Check, Plus, Trash2 } from 'lucide-react';
import { useState } from 'react';
import {
  formatTableId,
  type PolymorphicForeignKeyConfig,
  type PolymorphicTargetConfig,
  type TableConfig,
  type TableDef,
} from '../../types';
import { useStableRowIds, withStableKeys } from '../../utils/listKeys';
import { RuleFormHeader, RuleRowActions, type UndoDeleteNotifier, useEscapeToCancel } from './ruleAccordionShared';

interface TargetDraftRow {
  discriminator: string;
  table: string;
  column: string;
  weight: number | string;
}

export interface PolymorphicFkEditorProps {
  allTables: TableDef[];
  tableConfig: TableConfig;
  columnOptions: string[];
  canEdit: boolean;
  onUpdateTableConfig: (patch: Partial<TableConfig>) => void;
  onShowUndoDelete: UndoDeleteNotifier;
}

export function PolymorphicFkEditor({
  allTables,
  tableConfig,
  columnOptions,
  canEdit,
  onUpdateTableConfig,
  onShowUndoDelete,
}: PolymorphicFkEditorProps) {
  const pfks = tableConfig.polymorphicForeignKeys ?? [];
  const [editingIdx, setEditingIdx] = useState<number | null>(null);
  const [discCol, setDiscCol] = useState<string | null>(columnOptions[0] ?? null);
  const [targetCol, setTargetCol] = useState<string | null>(columnOptions[1] ?? null);
  const [matchCol, setMatchCol] = useState('');
  const [localCol, setLocalCol] = useState<string | null>(null);
  const [targetRows, setTargetRows] = useState<TargetDraftRow[]>([
    { discriminator: '', table: '', column: '', weight: 1 },
  ]);
  const targetRowIds = useStableRowIds(targetRows.length, 'pfk-target');

  useEscapeToCancel(editingIdx != null, resetForm);

  const tableOptions = allTables.map((t) => formatTableId(t.id));

  function resetForm() {
    setEditingIdx(null);
    setDiscCol(columnOptions[0] ?? null);
    setTargetCol(columnOptions[1] ?? null);
    setMatchCol('');
    setLocalCol(null);
    setTargetRows([{ discriminator: '', table: '', column: '', weight: 1 }]);
  }

  function startEdit(idx: number) {
    const p = pfks[idx];
    setEditingIdx(idx);
    setDiscCol(p.discriminatorColumn);
    setTargetCol(p.targetColumn);
    setMatchCol(p.matchColumn ?? '');
    setLocalCol(p.localColumn ?? null);
    const rows = Object.entries(p.targets ?? {}).map(([disc, tgt]) => ({
      discriminator: disc,
      table: tgt.table,
      column: tgt.column,
      weight: p.weights?.[disc] ?? 1,
    }));
    setTargetRows(rows.length > 0 ? rows : [{ discriminator: '', table: '', column: '', weight: 1 }]);
  }

  function handleSave() {
    if (!canEdit || !discCol || !targetCol || discCol === targetCol) return;
    const targets: Record<string, PolymorphicTargetConfig> = {};
    const weights: Record<string, number> = {};
    for (const r of targetRows) {
      const key = r.discriminator.trim();
      if (!key || !r.table.trim() || !r.column.trim()) continue;
      targets[key] = { table: r.table.trim(), column: r.column.trim() };
      const w = Number(r.weight);
      if (Number.isFinite(w) && w > 0) weights[key] = Math.round(w);
    }
    if (Object.keys(targets).length === 0) return;

    const next: PolymorphicForeignKeyConfig = {
      discriminatorColumn: discCol,
      targetColumn: targetCol,
      matchColumn: matchCol.trim() || undefined,
      localColumn: localCol?.trim() || undefined,
      weights: Object.keys(weights).length > 0 ? weights : undefined,
      targets,
    };
    const updated = editingIdx != null ? pfks.map((item, i) => (i === editingIdx ? next : item)) : [...pfks, next];
    onUpdateTableConfig({ polymorphicForeignKeys: updated });
    resetForm();
  }

  return (
    <Stack gap="xs">
      <Text size="xs" c="dimmed">
        Route a polymorphic <Code>(discriminator, target_id)</Code> pair across multiple parent tables with optional
        selection weights and tenant scoping (<Code>target[matchColumn] == row[localColumn]</Code>).
      </Text>

      {withStableKeys(pfks, (p) => `${p.discriminatorColumn}|${p.targetColumn}`).map(({ item: p, key, index: i }) => (
        <Group
          key={key}
          justify="space-between"
          p={8}
          bg={editingIdx === i ? 'var(--mantine-color-indigo-light)' : undefined}
          style={{ border: '1px solid var(--sdg-border)', borderRadius: 6 }}
        >
          <Group gap="xs" wrap="wrap">
            <Badge size="xs" color="indigo" variant="light">
              Polymorphic FK
            </Badge>
            <Code>
              ({p.discriminatorColumn}, {p.targetColumn})
            </Code>
            <Text size="xs" c="dimmed">
              {Object.entries(p.targets ?? {})
                .map(([d, t]) => `${d}→${t.table}.${t.column}${p.weights?.[d] != null ? ` (w=${p.weights[d]})` : ''}`)
                .join(', ')}
            </Text>
            {p.matchColumn && p.localColumn && (
              <Badge size="xs" color="gray" variant="outline">
                scope: {p.matchColumn}={p.localColumn}
              </Badge>
            )}
          </Group>
          {canEdit && (
            <RuleRowActions
              editLabel="Edit polymorphic FK"
              deleteLabel="Delete polymorphic FK"
              editColor="indigo"
              onEdit={() => startEdit(i)}
              onDelete={() => {
                const prev = pfks;
                onUpdateTableConfig({ polymorphicForeignKeys: pfks.filter((_, idx) => idx !== i) });
                if (editingIdx === i) resetForm();
                onShowUndoDelete(`Removed Polymorphic FK (${p.discriminatorColumn})`, {
                  polymorphicForeignKeys: prev,
                });
              }}
            />
          )}
        </Group>
      ))}

      {canEdit && (
        <Card withBorder p="xs" radius="sm">
          <Stack gap="xs">
            {editingIdx != null && (
              <RuleFormHeader
                title={`Editing Polymorphic FK #${editingIdx + 1}`}
                color="indigo"
                isEditing
                onCancel={resetForm}
              />
            )}
            <SimpleGrid cols={{ base: 1, sm: 4 }} spacing="xs">
              <Select
                size="xs"
                label="Discriminator Column"
                data={columnOptions}
                value={discCol}
                onChange={setDiscCol}
              />
              <Select
                size="xs"
                label="Target ID Column"
                data={columnOptions}
                value={targetCol}
                onChange={setTargetCol}
              />
              <TextInput
                size="xs"
                label="Target Match Column (opt)"
                placeholder="tenant_id"
                ff="monospace"
                value={matchCol}
                onChange={(e) => setMatchCol(e.currentTarget.value)}
              />
              <Select
                size="xs"
                label="Local Scope Column (opt)"
                clearable
                data={columnOptions}
                value={localCol}
                onChange={setLocalCol}
              />
            </SimpleGrid>

            <Group justify="space-between">
              <Text size="xs" fw={600} c="dimmed">
                Target Mappings &amp; Weights
              </Text>
              <Button
                size="compact-xs"
                variant="light"
                leftSection={<Plus size={12} />}
                onClick={() =>
                  setTargetRows((prev) => [...prev, { discriminator: '', table: '', column: '', weight: 1 }])
                }
              >
                Add Target
              </Button>
            </Group>

            {targetRows.map((tr, ri) => {
              const tgtTableDef = allTables.find((t) => formatTableId(t.id) === tr.table || t.id.name === tr.table);
              const tgtCols = tgtTableDef?.columns.map((c) => c.name) ?? [];
              return (
                <Group key={targetRowIds.ids[ri]} align="flex-end" gap="xs" wrap="nowrap">
                  <TextInput
                    size="xs"
                    label="Discriminator Value"
                    placeholder="ORDER"
                    style={{ flex: 1 }}
                    value={tr.discriminator}
                    onChange={(e) => {
                      const val = e.currentTarget.value;
                      setTargetRows((prev) => prev.map((r, i) => (i === ri ? { ...r, discriminator: val } : r)));
                    }}
                  />
                  <Select
                    size="xs"
                    label="Target Table"
                    searchable
                    data={tableOptions}
                    style={{ flex: 1.5 }}
                    value={tr.table || null}
                    onChange={(val) =>
                      setTargetRows((prev) =>
                        prev.map((r, i) => (i === ri ? { ...r, table: val ?? '', column: '' } : r))
                      )
                    }
                  />
                  <Select
                    size="xs"
                    label="Target Column"
                    searchable
                    data={tgtCols}
                    style={{ flex: 1.2 }}
                    value={tr.column || null}
                    onChange={(val) =>
                      setTargetRows((prev) => prev.map((r, i) => (i === ri ? { ...r, column: val ?? '' } : r)))
                    }
                  />
                  <NumberInput
                    size="xs"
                    label="Weight"
                    min={1}
                    w={80}
                    value={tr.weight}
                    onChange={(val) =>
                      setTargetRows((prev) => prev.map((r, i) => (i === ri ? { ...r, weight: val } : r)))
                    }
                  />
                  <ActionIcon
                    className="sdg-danger-hover"
                    size="sm"
                    variant="subtle"
                    color="gray"
                    aria-label="Remove target"
                    disabled={targetRows.length <= 1}
                    onClick={() => {
                      targetRowIds.removeAt(ri);
                      setTargetRows((prev) => prev.filter((_, i) => i !== ri));
                    }}
                  >
                    <Trash2 size={13} />
                  </ActionIcon>
                </Group>
              );
            })}

            <Group justify="flex-end">
              <Button
                size="xs"
                leftSection={editingIdx != null ? <Check size={13} /> : <Plus size={13} />}
                disabled={
                  !discCol ||
                  !targetCol ||
                  discCol === targetCol ||
                  !targetRows.some((r) => r.discriminator.trim() && r.table.trim() && r.column.trim())
                }
                onClick={handleSave}
              >
                {editingIdx != null ? 'Update Polymorphic FK' : 'Add Polymorphic FK'}
              </Button>
            </Group>
          </Stack>
        </Card>
      )}
    </Stack>
  );
}
