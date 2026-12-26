import { Badge, Button, Card, Code, Group, MultiSelect, Stack, Switch, Text, TextInput } from '@mantine/core';
import { Check, KeyRound, Layers, Plus, Split } from 'lucide-react';
import { useState } from 'react';
import type {
  BusinessInvariantConfig,
  ExclusiveGroupConfig,
  LogicalUniqueKeyConfig,
  RowInvariantConfig,
  TableConfig,
} from '../../types';
import { withStableKeys } from '../../utils/listKeys';
import { formatSpelToPlainEnglish, VisualConditionBuilder } from '../VisualConditionBuilder';
import {
  RuleFormHeader,
  RuleRowActions,
  RuleSectionFrame,
  type UndoDeleteNotifier,
  useEscapeToCancel,
} from './ruleAccordionShared';

interface RowConstraintsAccordionsProps {
  framelessSection?: 'xor' | 'unique' | 'row-rules';
  tableKey: string;
  columnOptions: string[];
  nullableColumnOptions: string[];
  exclusiveGroups: ExclusiveGroupConfig[];
  logicalUniques: LogicalUniqueKeyConfig[];
  rowInvariants: RowInvariantConfig[];
  canEdit: boolean;
  autoVerify: boolean;
  onUpdateTableConfig: (patch: Partial<TableConfig>) => void;
  onAddInvariant?: (inv: BusinessInvariantConfig) => void;
  onShowUndoDelete: UndoDeleteNotifier;
}

export function RowConstraintsAccordions({
  framelessSection,
  tableKey,
  columnOptions,
  nullableColumnOptions,
  exclusiveGroups,
  logicalUniques,
  rowInvariants,
  canEdit,
  autoVerify,
  onUpdateTableConfig,
  onAddInvariant,
  onShowUndoDelete,
}: RowConstraintsAccordionsProps) {
  const [editingXorIdx, setEditingXorIdx] = useState<number | null>(null);
  const [xorName, setXorName] = useState('');
  const [xorCols, setXorCols] = useState<string[]>([]);
  const [xorReq, setXorReq] = useState(true);

  const [editingLukIdx, setEditingLukIdx] = useState<number | null>(null);
  const [lukName, setLukName] = useState('');
  const [lukCols, setLukCols] = useState<string[]>([]);
  const [lukWhere, setLukWhere] = useState('');

  const [editingRiIdx, setEditingRiIdx] = useState<number | null>(null);
  const [riName, setRiName] = useState('');
  const [riExpr, setRiExpr] = useState('');

  useEscapeToCancel(editingXorIdx != null || editingLukIdx != null || editingRiIdx != null, () => {
    resetXorForm();
    resetLukForm();
    resetRiForm();
  });

  function resetXorForm() {
    setEditingXorIdx(null);
    setXorName('');
    setXorCols([]);
    setXorReq(true);
  }

  function startEditXor(idx: number) {
    const eg = exclusiveGroups[idx];
    setEditingXorIdx(idx);
    setXorName(eg.name ?? '');
    setXorCols(eg.columns ?? []);
    setXorReq(eg.required !== false);
  }

  function saveExclusiveGroup() {
    if (!canEdit || xorCols.length < 2) return;
    const name = xorName.trim() || `XOR (${xorCols.join(' / ')})`;
    const next: ExclusiveGroupConfig = { name, columns: xorCols, required: xorReq };
    const updated =
      editingXorIdx != null
        ? exclusiveGroups.map((item, i) => (i === editingXorIdx ? next : item))
        : [...exclusiveGroups, next];
    onUpdateTableConfig({ exclusiveGroups: updated });
    if (editingXorIdx == null && autoVerify && onAddInvariant) {
      onAddInvariant({
        name: `Verify: ${name}`,
        type: 'EXCLUSIVE_GROUP',
        table: tableKey,
        columns: xorCols,
        required: xorReq,
      });
    }
    resetXorForm();
  }

  function resetLukForm() {
    setEditingLukIdx(null);
    setLukName('');
    setLukCols([]);
    setLukWhere('');
  }

  function startEditLuk(idx: number) {
    const luk = logicalUniques[idx];
    setEditingLukIdx(idx);
    setLukName(luk.name ?? '');
    setLukCols(luk.columns ?? []);
    setLukWhere(luk.where ?? '');
  }

  function saveLogicalUnique() {
    if (!canEdit || lukCols.length === 0) return;
    const name = lukName.trim() || `Unique (${lukCols.join(', ')})`;
    const next: LogicalUniqueKeyConfig = {
      name,
      columns: lukCols,
      where: lukWhere.trim() || undefined,
    };
    const updated =
      editingLukIdx != null
        ? logicalUniques.map((item, i) => (i === editingLukIdx ? next : item))
        : [...logicalUniques, next];
    onUpdateTableConfig({ logicalUniqueKeys: updated });
    if (editingLukIdx == null && autoVerify && onAddInvariant) {
      onAddInvariant({
        name: `Verify: ${name}`,
        type: 'LOGICAL_UNIQUE',
        table: tableKey,
        columns: lukCols,
        when: lukWhere.trim() || undefined,
      });
    }
    resetLukForm();
  }

  function resetRiForm() {
    setEditingRiIdx(null);
    setRiName('');
    setRiExpr('');
  }

  function startEditRi(idx: number) {
    const ri = rowInvariants[idx];
    setEditingRiIdx(idx);
    setRiName(ri.name ?? '');
    setRiExpr(ri.expression ?? '');
  }

  function saveRowInvariant() {
    if (!canEdit || !riExpr.trim()) return;
    const name = riName.trim() || `Row Rule ${editingRiIdx != null ? editingRiIdx + 1 : rowInvariants.length + 1}`;
    const next: RowInvariantConfig = { name, expression: riExpr.trim() };
    const updated =
      editingRiIdx != null
        ? rowInvariants.map((item, i) => (i === editingRiIdx ? next : item))
        : [...rowInvariants, next];
    onUpdateTableConfig({ rowInvariants: updated });
    if (editingRiIdx == null && autoVerify && onAddInvariant) {
      onAddInvariant({
        name: `Verify: ${name}`,
        type: 'ROW_PREDICATE',
        table: tableKey,
        expression: riExpr.trim(),
      });
    }
    resetRiForm();
  }

  const showXor = !framelessSection || framelessSection === 'xor';
  const showUnique = !framelessSection || framelessSection === 'unique';
  const showRowRules = !framelessSection || framelessSection === 'row-rules';
  const isFrameless = Boolean(framelessSection);

  return (
    <>
      {showXor && (
        <RuleSectionFrame
          frameless={isFrameless}
          value="xor"
          icon={<Split size={16} />}
          ruleId="xor"
          badge={
            exclusiveGroups.length > 0 ? (
              <Badge size="xs" color="orange">
                {exclusiveGroups.length}
              </Badge>
            ) : undefined
          }
        >
          <Stack gap="xs">
            <Text size="xs" c="dimmed">
              Ensure each generated row populates <strong>exactly one</strong> (or at most one) of the selected nullable
              columns while forcing the other branches to <Code>NULL</Code>.
            </Text>
            {withStableKeys(exclusiveGroups, (eg) => `${eg.name ?? ''}|${eg.columns.join(',')}`).map(
              ({ item: eg, key, index: i }) => (
                <Group
                  key={key}
                  justify="space-between"
                  p={8}
                  bg={editingXorIdx === i ? 'var(--mantine-color-orange-light)' : undefined}
                  style={{ border: '1px solid var(--sdg-border)', borderRadius: 6 }}
                >
                  <Group gap="xs">
                    <Badge size="xs" color="orange">
                      {eg.required !== false ? 'EXACTLY 1' : 'AT MOST 1'}
                    </Badge>
                    <Text size="xs" fw={500}>
                      {eg.name}
                    </Text>
                    <Code>{eg.columns.join(' OR ')}</Code>
                  </Group>
                  {canEdit && (
                    <RuleRowActions
                      editLabel="Edit XOR group"
                      deleteLabel="Delete XOR group"
                      editColor="orange"
                      onEdit={() => startEditXor(i)}
                      onDelete={() => {
                        const prev = exclusiveGroups;
                        onUpdateTableConfig({ exclusiveGroups: exclusiveGroups.filter((_, idx) => idx !== i) });
                        if (editingXorIdx === i) resetXorForm();
                        onShowUndoDelete(`Removed "${eg.name || 'XOR rule'}"`, { exclusiveGroups: prev });
                      }}
                    />
                  )}
                </Group>
              )
            )}
            {canEdit &&
              (nullableColumnOptions.length >= 2 ? (
                <Card withBorder p="xs" radius="sm">
                  <Stack gap="xs">
                    {editingXorIdx != null && (
                      <RuleFormHeader
                        title={`Editing XOR Rule #${editingXorIdx + 1}`}
                        color="orange"
                        isEditing
                        onCancel={resetXorForm}
                      />
                    )}
                    <Group align="flex-end" gap="xs">
                      <TextInput
                        size="xs"
                        label="Rule Name"
                        placeholder="Payment Method XOR"
                        value={xorName}
                        onChange={(e) => setXorName(e.currentTarget.value)}
                        style={{ flex: 1 }}
                      />
                      <MultiSelect
                        size="xs"
                        label="Nullable Columns (pick 2+)"
                        data={nullableColumnOptions}
                        value={xorCols}
                        onChange={setXorCols}
                        style={{ flex: 2 }}
                      />
                      <Switch
                        size="xs"
                        label="Required"
                        checked={xorReq}
                        onChange={(e) => setXorReq(e.currentTarget.checked)}
                        mb={6}
                      />
                      <Button
                        size="xs"
                        leftSection={editingXorIdx != null ? <Check size={13} /> : <Plus size={13} />}
                        onClick={saveExclusiveGroup}
                        disabled={xorCols.length < 2}
                      >
                        {editingXorIdx != null ? 'Update XOR' : 'Add XOR'}
                      </Button>
                    </Group>
                  </Stack>
                </Card>
              ) : (
                <Text size="xs" c="dimmed" fs="italic">
                  Requires at least 2 nullable columns on this table.
                </Text>
              ))}
          </Stack>
        </RuleSectionFrame>
      )}

      {showUnique && (
        <RuleSectionFrame
          frameless={isFrameless}
          value="unique"
          icon={<KeyRound size={16} />}
          ruleId="unique"
          badge={
            logicalUniques.length > 0 ? (
              <Badge size="xs" color="gray">
                {logicalUniques.length}
              </Badge>
            ) : undefined
          }
        >
          <Stack gap="xs">
            <Text size="xs" c="dimmed">
              Enforce uniqueness across one or more columns even without a physical SQL <Code>UNIQUE</Code> constraint —
              with an optional filter (e.g., at most 1 <Code>ACTIVE</Code> record per key).
            </Text>
            {withStableKeys(
              logicalUniques,
              (luk) => `${luk.name ?? ''}|${luk.columns.join(',')}|${luk.where ?? ''}`
            ).map(({ item: luk, key, index: i }) => (
              <Group
                key={key}
                justify="space-between"
                p={8}
                bg={editingLukIdx === i ? 'var(--mantine-color-gray-light)' : undefined}
                style={{ border: '1px solid var(--sdg-border)', borderRadius: 6 }}
              >
                <Group gap="xs">
                  <Text size="xs" fw={500}>
                    {luk.name}
                  </Text>
                  <Code>({luk.columns.join(', ')})</Code>
                  {luk.where && (
                    <Text size="xs" c="dimmed">
                      when {formatSpelToPlainEnglish(luk.where)}
                    </Text>
                  )}
                </Group>
                {canEdit && (
                  <RuleRowActions
                    editLabel="Edit unique key"
                    deleteLabel="Delete unique key"
                    editColor="gray"
                    onEdit={() => startEditLuk(i)}
                    onDelete={() => {
                      const prev = logicalUniques;
                      onUpdateTableConfig({ logicalUniqueKeys: logicalUniques.filter((_, idx) => idx !== i) });
                      if (editingLukIdx === i) resetLukForm();
                      onShowUndoDelete(`Removed "${luk.name || 'Unique key'}"`, { logicalUniqueKeys: prev });
                    }}
                  />
                )}
              </Group>
            ))}
            {canEdit && (
              <Card withBorder p="xs" radius="sm">
                <Stack gap="xs">
                  {editingLukIdx != null && (
                    <RuleFormHeader
                      title={`Editing Unique Key #${editingLukIdx + 1}`}
                      color="gray"
                      isEditing
                      onCancel={resetLukForm}
                    />
                  )}
                  <Group align="flex-end" gap="xs">
                    <TextInput
                      size="xs"
                      label="Rule Name"
                      placeholder="One ACTIVE per org + module"
                      value={lukName}
                      onChange={(e) => setLukName(e.currentTarget.value)}
                      style={{ flex: 1 }}
                    />
                    <MultiSelect
                      size="xs"
                      label="Unique Columns"
                      data={columnOptions}
                      value={lukCols}
                      onChange={setLukCols}
                      style={{ flex: 2 }}
                    />
                  </Group>
                  <VisualConditionBuilder
                    variable="row"
                    columns={columnOptions}
                    value={lukWhere}
                    onChange={setLukWhere}
                    label="Optional filter (leave blank to enforce across all rows)"
                    placeholderValue="e.g. ACTIVE"
                  />
                  <Group justify="flex-end">
                    <Button
                      size="xs"
                      leftSection={editingLukIdx != null ? <Check size={13} /> : <Plus size={13} />}
                      onClick={saveLogicalUnique}
                      disabled={lukCols.length === 0}
                    >
                      {editingLukIdx != null ? 'Update Unique Key' : 'Add Unique Key'}
                    </Button>
                  </Group>
                </Stack>
              </Card>
            )}
          </Stack>
        </RuleSectionFrame>
      )}

      {showRowRules && (
        <RuleSectionFrame
          frameless={isFrameless}
          value="row-rules"
          icon={<Layers size={16} />}
          ruleId="row-rules"
          badge={
            rowInvariants.length > 0 ? (
              <Badge size="xs" color="gray">
                {rowInvariants.length}
              </Badge>
            ) : undefined
          }
        >
          <Stack gap="xs">
            <Text size="xs" c="dimmed">
              Enforce custom row-level conditions during generation (automatically retries any candidate row that
              violates the rule).
            </Text>
            {withStableKeys(rowInvariants, (ri) => `${ri.name ?? ''}|${ri.expression ?? ''}`).map(
              ({ item: ri, key, index: i }) => (
                <Group
                  key={key}
                  justify="space-between"
                  p={8}
                  bg={editingRiIdx === i ? 'var(--mantine-color-gray-light)' : undefined}
                  style={{ border: '1px solid var(--sdg-border)', borderRadius: 6 }}
                >
                  <Group gap="xs">
                    <Text size="xs" fw={500}>
                      {ri.name}
                    </Text>
                    <Code>{formatSpelToPlainEnglish(ri.expression)}</Code>
                  </Group>
                  {canEdit && (
                    <RuleRowActions
                      editLabel="Edit row rule"
                      deleteLabel="Delete row rule"
                      editColor="gray"
                      onEdit={() => startEditRi(i)}
                      onDelete={() => {
                        const prev = rowInvariants;
                        onUpdateTableConfig({ rowInvariants: rowInvariants.filter((_, idx) => idx !== i) });
                        if (editingRiIdx === i) resetRiForm();
                        onShowUndoDelete(`Removed "${ri.name || 'Row rule'}"`, { rowInvariants: prev });
                      }}
                    />
                  )}
                </Group>
              )
            )}
            {canEdit && (
              <Card withBorder p="xs" radius="sm">
                <Stack gap="xs">
                  {editingRiIdx != null && (
                    <RuleFormHeader
                      title={`Editing Row Rule #${editingRiIdx + 1}`}
                      color="gray"
                      isEditing
                      onCancel={resetRiForm}
                    />
                  )}
                  <TextInput
                    size="xs"
                    label="Rule Name"
                    placeholder="Amount must be positive"
                    value={riName}
                    onChange={(e) => setRiName(e.currentTarget.value)}
                  />
                  <VisualConditionBuilder
                    variable="row"
                    columns={columnOptions}
                    value={riExpr}
                    onChange={setRiExpr}
                    label="Every generated row must satisfy"
                    placeholderValue="e.g. 0"
                  />
                  <Group justify="flex-end">
                    <Button
                      size="xs"
                      leftSection={editingRiIdx != null ? <Check size={13} /> : <Plus size={13} />}
                      onClick={saveRowInvariant}
                      disabled={!riExpr.trim()}
                    >
                      {editingRiIdx != null ? 'Update Row Rule' : 'Add Row Rule'}
                    </Button>
                  </Group>
                </Stack>
              </Card>
            )}
          </Stack>
        </RuleSectionFrame>
      )}
    </>
  );
}
