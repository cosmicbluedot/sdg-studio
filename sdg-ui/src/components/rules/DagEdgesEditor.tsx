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
  Switch,
  Text,
  TextInput,
} from '@mantine/core';
import { Check, Plus } from 'lucide-react';
import { useState } from 'react';
import type { DagEdgeConfig, TableConfig } from '../../types';
import { withStableKeys } from '../../utils/listKeys';
import { RuleFormHeader, RuleRowActions, type UndoDeleteNotifier, useEscapeToCancel } from './ruleAccordionShared';

export interface DagEdgesEditorProps {
  tableConfig: TableConfig;
  columnOptions: string[];
  canEdit: boolean;
  onUpdateTableConfig: (patch: Partial<TableConfig>) => void;
  onShowUndoDelete: UndoDeleteNotifier;
}

export function DagEdgesEditor({
  tableConfig,
  columnOptions,
  canEdit,
  onUpdateTableConfig,
  onShowUndoDelete,
}: DagEdgesEditorProps) {
  const edges = tableConfig.dagEdges ?? [];
  const [editingIdx, setEditingIdx] = useState<number | null>(null);
  const [name, setName] = useState('');
  const [sourceCol, setSourceCol] = useState<string | null>(columnOptions[0] ?? null);
  const [targetCol, setTargetCol] = useState<string | null>(columnOptions[1] ?? null);
  const [enforceAcyclic, setEnforceAcyclic] = useState(true);
  const [allowDupes, setAllowDupes] = useState(false);
  const [maxIn, setMaxIn] = useState<number | string>('');
  const [maxOut, setMaxOut] = useState<number | string>('');

  useEscapeToCancel(editingIdx != null, resetForm);

  function resetForm() {
    setEditingIdx(null);
    setName('');
    setSourceCol(columnOptions[0] ?? null);
    setTargetCol(columnOptions[1] ?? null);
    setEnforceAcyclic(true);
    setAllowDupes(false);
    setMaxIn('');
    setMaxOut('');
  }

  function startEdit(idx: number) {
    const e = edges[idx];
    setEditingIdx(idx);
    setName(e.name ?? '');
    setSourceCol(e.sourceColumn);
    setTargetCol(e.targetColumn);
    setEnforceAcyclic(e.enforceAcyclic !== false);
    setAllowDupes(Boolean(e.allowDuplicateEdges));
    setMaxIn(e.maxInDegree ?? '');
    setMaxOut(e.maxOutDegree ?? '');
  }

  function handleSave() {
    if (!canEdit || !sourceCol || !targetCol || sourceCol === targetCol) return;
    const next: DagEdgeConfig = {
      name: name.trim() || `${sourceCol} → ${targetCol}`,
      sourceColumn: sourceCol,
      targetColumn: targetCol,
      enforceAcyclic,
      allowDuplicateEdges: allowDupes,
      maxInDegree: maxIn === '' ? undefined : Math.max(1, Number(maxIn)),
      maxOutDegree: maxOut === '' ? undefined : Math.max(1, Number(maxOut)),
    };
    const updated = editingIdx != null ? edges.map((item, i) => (i === editingIdx ? next : item)) : [...edges, next];
    onUpdateTableConfig({ dagEdges: updated });
    resetForm();
  }

  return (
    <Stack gap="xs">
      <Text size="xs" c="dimmed">
        Enforce directed acyclic graph (DAG) edges on bridge/dependency tables (<Code>u_ordinal &lt; v_ordinal</Code>),
        optional edge deduplication, and bounded in/out-degrees (supported in <Code>COMPONENT</Code> / unsharded runs).
      </Text>

      {withStableKeys(edges, (d) => `${d.name ?? ''}|${d.sourceColumn}|${d.targetColumn}`).map(
        ({ item: d, key, index: i }) => (
          <Group
            key={key}
            justify="space-between"
            p={8}
            bg={editingIdx === i ? 'var(--mantine-color-indigo-light)' : undefined}
            style={{ border: '1px solid var(--sdg-border)', borderRadius: 6 }}
          >
            <Group gap="xs" wrap="wrap">
              <Badge size="xs" color="indigo" variant="light">
                {d.enforceAcyclic !== false ? 'Acyclic DAG' : 'Graph Edge'}
              </Badge>
              <Text size="xs" fw={600}>
                {d.name || `${d.sourceColumn} → ${d.targetColumn}`}
              </Text>
              <Code>
                {d.sourceColumn} → {d.targetColumn}
                {d.allowDuplicateEdges ? ' (multi-edge)' : ' (unique)'}
                {d.maxInDegree != null ? ` · maxIn=${d.maxInDegree}` : ''}
                {d.maxOutDegree != null ? ` · maxOut=${d.maxOutDegree}` : ''}
              </Code>
            </Group>
            {canEdit && (
              <RuleRowActions
                editLabel="Edit DAG edge"
                deleteLabel="Delete DAG edge"
                editColor="indigo"
                onEdit={() => startEdit(i)}
                onDelete={() => {
                  const prev = edges;
                  onUpdateTableConfig({ dagEdges: edges.filter((_, idx) => idx !== i) });
                  if (editingIdx === i) resetForm();
                  onShowUndoDelete(`Removed "${d.name || 'DAG edge'}"`, { dagEdges: prev });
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
                title={`Editing DAG Edge #${editingIdx + 1}`}
                color="indigo"
                isEditing
                onCancel={resetForm}
              />
            )}
            <SimpleGrid cols={{ base: 1, sm: 3 }} spacing="xs">
              <TextInput
                size="xs"
                label="Rule Name"
                placeholder="Task dependency DAG"
                value={name}
                onChange={(e) => setName(e.currentTarget.value)}
              />
              <Select
                size="xs"
                label="Source Node Column"
                data={columnOptions}
                value={sourceCol}
                onChange={setSourceCol}
              />
              <Select
                size="xs"
                label="Target Node Column"
                data={columnOptions}
                value={targetCol}
                onChange={setTargetCol}
              />
            </SimpleGrid>
            <Group align="flex-end" gap="sm" wrap="wrap">
              <NumberInput
                size="xs"
                label="Max In-Degree (opt)"
                placeholder="∞"
                min={1}
                w={140}
                value={maxIn}
                onChange={setMaxIn}
              />
              <NumberInput
                size="xs"
                label="Max Out-Degree (opt)"
                placeholder="∞"
                min={1}
                w={140}
                value={maxOut}
                onChange={setMaxOut}
              />
              <Switch
                size="xs"
                label="Enforce Acyclic"
                pb={6}
                checked={enforceAcyclic}
                onChange={(e) => setEnforceAcyclic(e.currentTarget.checked)}
              />
              <Switch
                size="xs"
                label="Allow Duplicate Edges"
                pb={6}
                checked={allowDupes}
                onChange={(e) => setAllowDupes(e.currentTarget.checked)}
              />
              <Button
                size="xs"
                leftSection={editingIdx != null ? <Check size={13} /> : <Plus size={13} />}
                disabled={!sourceCol || !targetCol || sourceCol === targetCol}
                onClick={handleSave}
              >
                {editingIdx != null ? 'Update DAG Edge' : 'Add DAG Edge'}
              </Button>
            </Group>
          </Stack>
        </Card>
      )}
    </Stack>
  );
}
