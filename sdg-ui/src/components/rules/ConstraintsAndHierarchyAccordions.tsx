import { useState } from 'react';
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
import { Check, GitBranch, KeyRound, Layers, Plus, Split, Trash2 } from 'lucide-react';
import type {
  BusinessInvariantConfig,
  ColumnRuleConfig,
  ExclusiveGroupConfig,
  LogicalUniqueKeyConfig,
  ParentCardinalityRuleConfig,
  RowInvariantConfig,
  SelfRefHierarchyConfig,
  TableConfig,
} from '../../types';
import { RuleExamplePopover } from '../RuleExamplePopover';
import { withStableKeys } from '../../utils/listKeys';
import { formatSpelToPlainEnglish, VisualConditionBuilder, type ParentColumnSource } from '../VisualConditionBuilder';
import {
  RuleAccordionHeader,
  RuleFormHeader,
  RuleRowActions,
  useEscapeToCancel,
  type UndoDeleteNotifier,
} from './ruleAccordionShared';

interface CardinalityRuleAccordionProps {
  tableName: string;
  tableKey: string;
  pcrRules: ParentCardinalityRuleConfig[];
  existingParentTable?: string;
  drivingParentKey: string | null;
  columnOptions: string[];
  parentColumnOptions: string[];
  parentSources: ParentColumnSource[];
  canEdit: boolean;
  autoVerify: boolean;
  onUpdateTableConfig: (patch: Partial<TableConfig>) => void;
  onAddInvariant?: (inv: BusinessInvariantConfig) => void;
  onShowUndoDelete: UndoDeleteNotifier;
}

export function CardinalityRuleAccordion({
  tableName,
  tableKey,
  pcrRules,
  existingParentTable,
  drivingParentKey,
  columnOptions,
  parentColumnOptions,
  parentSources,
  canEdit,
  autoVerify,
  onUpdateTableConfig,
  onAddInvariant,
  onShowUndoDelete,
}: CardinalityRuleAccordionProps) {
  const [editingPcrIdx, setEditingPcrIdx] = useState<number | null>(null);
  const [pcrName, setPcrName] = useState('');
  const [pcrWhen, setPcrWhen] = useState('');
  const [pcrMin, setPcrMin] = useState<number | string>(1);
  const [pcrMax, setPcrMax] = useState<number | string>(4);
  const [pcrDist, setPcrDist] = useState<string>('UNIFORM');
  const [pcrMean, setPcrMean] = useState<number | string>('');
  const [pcrDisp, setPcrDisp] = useState<number | string>('');
  const [pcrOvCol, setPcrOvCol] = useState<string | null>(null);
  const [pcrOvVal, setPcrOvVal] = useState('');

  useEscapeToCancel(editingPcrIdx != null, resetPcrForm);

  function resetPcrForm() {
    setEditingPcrIdx(null);
    setPcrName('');
    setPcrWhen('');
    setPcrMin(1);
    setPcrMax(4);
    setPcrDist('UNIFORM');
    setPcrMean('');
    setPcrDisp('');
    setPcrOvCol(null);
    setPcrOvVal('');
  }

  function startEditPcr(idx: number) {
    const r = pcrRules[idx];
    setEditingPcrIdx(idx);
    setPcrName(r.name ?? '');
    setPcrWhen(r.when ?? '');
    setPcrMin(r.minPerParent);
    setPcrMax(r.maxPerParent);
    setPcrDist(r.cardinalityDistribution ?? 'UNIFORM');
    setPcrMean(r.cardinalityMean ?? '');
    setPcrDisp(r.cardinalityDispersion ?? '');
    const firstOv = r.columnOverrides ? Object.entries(r.columnOverrides)[0] : undefined;
    setPcrOvCol(firstOv ? firstOv[0] : null);
    setPcrOvVal(firstOv ? String(firstOv[1].constantValue ?? '') : '');
  }

  function saveCardinalityRule() {
    if (!canEdit) return;
    const overrides: Record<string, ColumnRuleConfig> = {};
    if (pcrOvCol && pcrOvVal.trim()) {
      overrides[pcrOvCol] = { type: 'CONSTANT', constantValue: pcrOvVal.trim() };
    }
    const min = Number(pcrMin) || 0;
    const max = Math.max(min, Number(pcrMax) || 0);
    const name = pcrName.trim() || `Rule ${editingPcrIdx != null ? editingPcrIdx + 1 : pcrRules.length + 1}`;
    const next: ParentCardinalityRuleConfig = {
      name,
      when: pcrWhen.trim() || undefined,
      minPerParent: min,
      maxPerParent: max,
      cardinalityDistribution:
        pcrDist === 'UNIFORM' ? undefined : (pcrDist as ParentCardinalityRuleConfig['cardinalityDistribution']),
      cardinalityMean: pcrDist !== 'UNIFORM' && pcrMean !== '' ? Number(pcrMean) : undefined,
      cardinalityDispersion: pcrDist === 'NEGATIVE_BINOMIAL' && pcrDisp !== '' ? Number(pcrDisp) : undefined,
      columnOverrides: Object.keys(overrides).length > 0 ? overrides : undefined,
    };
    const updatedList =
      editingPcrIdx != null ? pcrRules.map((item, i) => (i === editingPcrIdx ? next : item)) : [...pcrRules, next];
    onUpdateTableConfig({
      parentTable: existingParentTable || drivingParentKey || undefined,
      parentCardinalityRules: updatedList,
    });
    if (editingPcrIdx == null && autoVerify && onAddInvariant && drivingParentKey) {
      onAddInvariant({
        name: `Verify: ${name}`,
        type: 'PARENT_CHILD_CARDINALITY',
        table: drivingParentKey,
        childTable: tableKey,
        when: pcrWhen.trim() ? pcrWhen.trim().replace(/#parent\[/g, '#row[') : undefined,
        minCount: min,
        maxCount: max,
      });
    }
    resetPcrForm();
  }

  return (
    <Accordion.Item value="cardinality">
      <RuleAccordionHeader
        icon={<GitBranch size={16} />}
        ruleId="cardinality"
        badge={
          pcrRules.length > 0 ? (
            <Badge size="xs" color="indigo">
              {pcrRules.length}
            </Badge>
          ) : undefined
        }
      />
      <Accordion.Panel>
        <Stack gap="sm">
          <Text size="xs" c="dimmed">
            Generate different numbers of rows in <strong>{tableName}</strong> depending on parent column values.
            Unmatched parents receive 0 rows (ideal for subtype tables).
          </Text>
          {pcrRules.length > 0 && (
            <Table withTableBorder fz="xs">
              <Table.Thead>
                <Table.Tr>
                  <Table.Th>Rule</Table.Th>
                  <Table.Th>When Parent Matches</Table.Th>
                  <Table.Th>Rows / Parent</Table.Th>
                  <Table.Th>Overrides</Table.Th>
                  {canEdit && <Table.Th w={72} />}
                </Table.Tr>
              </Table.Thead>
              <Table.Tbody>
                {withStableKeys(
                  pcrRules,
                  (r) => `${r.name ?? ''}|${r.when ?? ''}|${r.minPerParent}-${r.maxPerParent}`
                ).map(({ item: r, key, index: i }) => (
                  <Table.Tr key={key} bg={editingPcrIdx === i ? 'var(--mantine-color-indigo-light)' : undefined}>
                    <Table.Td fw={500}>{r.name || `Rule ${i + 1}`}</Table.Td>
                    <Table.Td>{formatSpelToPlainEnglish(r.when)}</Table.Td>
                    <Table.Td fw={600}>
                      {r.minPerParent}–{r.maxPerParent}
                      {r.cardinalityDistribution && r.cardinalityDistribution !== 'UNIFORM' && (
                        <Badge size="xs" ml={6} variant="light" color="indigo">
                          {r.cardinalityDistribution === 'NEGATIVE_BINOMIAL' ? 'Neg.Bin.' : 'Poisson'}
                        </Badge>
                      )}
                    </Table.Td>
                    <Table.Td>
                      {r.columnOverrides
                        ? Object.entries(r.columnOverrides)
                            .map(([k, v]) => `${k}=${v.constantValue ?? v.type}`)
                            .join(', ')
                        : '—'}
                    </Table.Td>
                    {canEdit && (
                      <Table.Td>
                        <RuleRowActions
                          editLabel="Edit rule"
                          deleteLabel="Delete rule"
                          editColor="indigo"
                          nowrap
                          onEdit={() => startEditPcr(i)}
                          onDelete={() => {
                            const prev = pcrRules;
                            onUpdateTableConfig({ parentCardinalityRules: pcrRules.filter((_, idx) => idx !== i) });
                            if (editingPcrIdx === i) resetPcrForm();
                            onShowUndoDelete(`Removed "${r.name || `Rule ${i + 1}`}"`, {
                              parentCardinalityRules: prev,
                            });
                          }}
                        />
                      </Table.Td>
                    )}
                  </Table.Tr>
                ))}
              </Table.Tbody>
            </Table>
          )}
          {canEdit && (
            <Card withBorder p="xs" radius="sm">
              <Stack gap="xs">
                <RuleFormHeader
                  title={editingPcrIdx != null ? `Editing Rule #${editingPcrIdx + 1}` : 'Add Conditional Count Rule'}
                  color={editingPcrIdx != null ? 'indigo' : 'dimmed'}
                  isEditing={editingPcrIdx != null}
                  onCancel={resetPcrForm}
                />
                <VisualConditionBuilder
                  variable="parent"
                  columns={parentColumnOptions}
                  parentSources={parentSources}
                  value={pcrWhen}
                  onChange={setPcrWhen}
                  label="When parent row matches"
                />
                <SimpleGrid cols={{ base: 1, sm: 5 }} spacing="xs" style={{ alignItems: 'end' }}>
                  <TextInput
                    size="xs"
                    label="Rule Name"
                    placeholder="Enterprise tier seats"
                    value={pcrName}
                    onChange={(e) => setPcrName(e.currentTarget.value)}
                  />
                  <NumberInput size="xs" label="Min Rows / Parent" min={0} value={pcrMin} onChange={setPcrMin} />
                  <NumberInput size="xs" label="Max Rows / Parent" min={0} value={pcrMax} onChange={setPcrMax} />
                  <Select
                    size="xs"
                    label={
                      <Group gap={4} display="inline-flex" wrap="nowrap">
                        <span>Count Curve</span>
                        <RuleExamplePopover ruleId="count-curve" />
                      </Group>
                    }
                    data={[
                      { value: 'UNIFORM', label: 'Flat' },
                      { value: 'POISSON', label: 'Poisson' },
                      { value: 'NEGATIVE_BINOMIAL', label: 'Spiky (Neg. Bin.)' },
                    ]}
                    value={pcrDist}
                    onChange={(v) => setPcrDist(v ?? 'UNIFORM')}
                  />
                  <Select
                    size="xs"
                    label="Optional Fixed Column"
                    clearable
                    data={columnOptions}
                    value={pcrOvCol}
                    onChange={setPcrOvCol}
                  />
                </SimpleGrid>
                {pcrDist !== 'UNIFORM' && (
                  <SimpleGrid cols={{ base: 1, sm: pcrDist === 'NEGATIVE_BINOMIAL' ? 2 : 1 }} spacing="xs">
                    <NumberInput
                      size="xs"
                      label="Average Rows / Parent (opt)"
                      placeholder="Auto"
                      min={0.1}
                      step={0.5}
                      value={pcrMean}
                      onChange={setPcrMean}
                    />
                    {pcrDist === 'NEGATIVE_BINOMIAL' && (
                      <NumberInput
                        size="xs"
                        label="Spikiness r (opt, smaller = spikier)"
                        placeholder="1.0"
                        min={0.1}
                        step={0.25}
                        value={pcrDisp}
                        onChange={setPcrDisp}
                      />
                    )}
                  </SimpleGrid>
                )}
                <Group justify="space-between" align="flex-end">
                  {pcrOvCol ? (
                    <TextInput
                      size="xs"
                      label={`Set ${pcrOvCol} =`}
                      placeholder="e.g. COLLABORATOR"
                      value={pcrOvVal}
                      onChange={(e) => setPcrOvVal(e.currentTarget.value)}
                      style={{ flex: 1 }}
                    />
                  ) : (
                    <div />
                  )}
                  <Button
                    size="xs"
                    leftSection={editingPcrIdx != null ? <Check size={13} /> : <Plus size={13} />}
                    onClick={saveCardinalityRule}
                  >
                    {editingPcrIdx != null ? 'Update Rule' : 'Add Rule'}
                  </Button>
                </Group>
              </Stack>
            </Card>
          )}
        </Stack>
      </Accordion.Panel>
    </Accordion.Item>
  );
}

interface RowConstraintsAccordionsProps {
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
  // Exclusive group (XOR) form + edit index
  const [editingXorIdx, setEditingXorIdx] = useState<number | null>(null);
  const [xorName, setXorName] = useState('');
  const [xorCols, setXorCols] = useState<string[]>([]);
  const [xorReq, setXorReq] = useState(true);

  // Logical unique key form + edit index
  const [editingLukIdx, setEditingLukIdx] = useState<number | null>(null);
  const [lukName, setLukName] = useState('');
  const [lukCols, setLukCols] = useState<string[]>([]);
  const [lukWhere, setLukWhere] = useState('');

  // Row validation rule form + edit index
  const [editingRiIdx, setEditingRiIdx] = useState<number | null>(null);
  const [riName, setRiName] = useState('');
  const [riExpr, setRiExpr] = useState('');

  useEscapeToCancel(editingXorIdx != null || editingLukIdx != null || editingRiIdx != null, () => {
    resetXorForm();
    resetLukForm();
    resetRiForm();
  });

  // ---- Handlers: XOR ----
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

  // ---- Handlers: Logical Unique Keys ----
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

  // ---- Handlers: Row Validation Rules ----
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

  return (
    <>
      {/* 4. Either / Or Columns (XOR) */}
      <Accordion.Item value="xor">
        <RuleAccordionHeader
          icon={<Split size={16} />}
          ruleId="xor"
          badge={
            exclusiveGroups.length > 0 ? (
              <Badge size="xs" color="orange">
                {exclusiveGroups.length}
              </Badge>
            ) : undefined
          }
        />
        <Accordion.Panel>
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
                  style={{ border: '1px solid var(--mantine-color-default-border)', borderRadius: 6 }}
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
        </Accordion.Panel>
      </Accordion.Item>

      {/* 5. Conditional / Logical Unique Keys */}
      <Accordion.Item value="unique">
        <RuleAccordionHeader
          icon={<KeyRound size={16} />}
          ruleId="unique"
          badge={
            logicalUniques.length > 0 ? (
              <Badge size="xs" color="gray">
                {logicalUniques.length}
              </Badge>
            ) : undefined
          }
        />
        <Accordion.Panel>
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
                style={{ border: '1px solid var(--mantine-color-default-border)', borderRadius: 6 }}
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
        </Accordion.Panel>
      </Accordion.Item>

      {/* 6. Row-Level Validation Rules */}
      <Accordion.Item value="row-rules">
        <RuleAccordionHeader
          icon={<Layers size={16} />}
          ruleId="row-rules"
          badge={
            rowInvariants.length > 0 ? (
              <Badge size="xs" color="gray">
                {rowInvariants.length}
              </Badge>
            ) : undefined
          }
        />
        <Accordion.Panel>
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
                  style={{ border: '1px solid var(--mantine-color-default-border)', borderRadius: 6 }}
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
        </Accordion.Panel>
      </Accordion.Item>
    </>
  );
}

interface SelfRefHierarchyAccordionProps {
  selfRef?: SelfRefHierarchyConfig;
  canEdit: boolean;
  onUpdateTableConfig: (patch: Partial<TableConfig>) => void;
  onShowUndoDelete: UndoDeleteNotifier;
}

export function SelfRefHierarchyAccordion({
  selfRef,
  canEdit,
  onUpdateTableConfig,
  onShowUndoDelete,
}: SelfRefHierarchyAccordionProps) {
  return (
    <Accordion.Item value="hierarchy">
      <RuleAccordionHeader
        icon={<GitBranch size={16} />}
        ruleId="hierarchy"
        badge={
          selfRef != null ? (
            <Badge size="xs" color="indigo">
              Max ≤ {selfRef.maxDepth ?? 5}
            </Badge>
          ) : undefined
        }
      />
      <Accordion.Panel>
        <Card withBorder p="xs" radius="sm">
          <Stack gap="xs">
            <Group justify="space-between">
              <Text size="xs" c="dimmed">
                Guarantees an acyclic hierarchy tree for self-referencing foreign keys whose depth never exceeds{' '}
                <Code>Max Tree Depth</Code>.
              </Text>
              {canEdit && selfRef != null && (
                <Button
                  size="compact-xs"
                  variant="light"
                  color="red"
                  leftSection={<Trash2 size={11} />}
                  onClick={() => {
                    const prev = selfRef;
                    onUpdateTableConfig({ selfRefHierarchy: undefined });
                    onShowUndoDelete('Removed Self-Referencing Tree Depth Limit', { selfRefHierarchy: prev });
                  }}
                >
                  Remove Limit
                </Button>
              )}
            </Group>
            <SimpleGrid cols={{ base: 1, sm: 2 }} spacing="xs">
              <NumberInput
                size="xs"
                label="Max Tree Depth"
                min={1}
                max={50}
                disabled={!canEdit}
                value={selfRef?.maxDepth ?? 5}
                onChange={(v) =>
                  onUpdateTableConfig({
                    selfRefHierarchy: { maxDepth: Number(v) || 5, rootRate: selfRef?.rootRate ?? 0.1 },
                  })
                }
              />
              <NumberInput
                size="xs"
                label="Top-Level Root Chance (%)"
                min={0}
                max={100}
                step={5}
                suffix="%"
                disabled={!canEdit}
                value={Math.round((selfRef?.rootRate ?? 0.1) * 100)}
                onChange={(v) =>
                  onUpdateTableConfig({
                    selfRefHierarchy: {
                      maxDepth: selfRef?.maxDepth ?? 5,
                      rootRate: Math.min(1, Math.max(0, (Number(v) || 10) / 100)),
                    },
                  })
                }
              />
            </SimpleGrid>
          </Stack>
        </Card>
      </Accordion.Panel>
    </Accordion.Item>
  );
}
