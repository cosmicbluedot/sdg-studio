import { useState } from 'react';
import {
  Accordion,
  ActionIcon,
  Badge,
  Button,
  Card,
  Group,
  NumberInput,
  Popover,
  Select,
  SimpleGrid,
  Stack,
  Switch,
  Table,
  Text,
  TextInput,
  Tooltip,
} from '@mantine/core';
import { Check, GitFork, Pencil, Plus, Trash2, X } from 'lucide-react';
import type {
  BusinessInvariantConfig,
  StateMachineConfig,
  StateMachineStateConfig,
  StateMachineTransitionConfig,
  TableConfig,
} from '../../types';
import { RULE_GUIDE_META, RuleExamplePopover } from '../RuleExamplePopover';
import {
  formatSpelToPlainEnglish,
  VisualConditionBuilder,
  type ParentColumnSource,
} from '../VisualConditionBuilder';
import {
  DAY_GAP_CURVE_OPTIONS,
  parseAnchorParentCol,
  useEscapeToCancel,
  type UndoDeleteNotifier,
} from './ruleAccordionShared';

interface StateMachineRuleAccordionProps {
  tableName: string;
  tableKey: string;
  stateMachine?: StateMachineConfig;
  canEdit: boolean;
  autoVerify: boolean;
  parentTableOptions: string[];
  drivingParentKey: string | null;
  columnOptions: string[];
  dateColumnOptions: string[];
  parentColumnOptions: string[];
  parentSources: ParentColumnSource[];
  anchorDropdownData: { value: string; label: string }[];
  onUpdateTableConfig: (patch: Partial<TableConfig>) => void;
  onAddInvariant?: (inv: BusinessInvariantConfig) => void;
  onShowUndoDelete: UndoDeleteNotifier;
}

export function StateMachineRuleAccordion({
  tableName,
  tableKey,
  stateMachine,
  canEdit,
  autoVerify,
  parentTableOptions,
  drivingParentKey,
  columnOptions,
  dateColumnOptions,
  parentColumnOptions,
  parentSources,
  anchorDropdownData,
  onUpdateTableConfig,
  onAddInvariant,
  onShowUndoDelete,
}: StateMachineRuleAccordionProps) {
  const [confirmRemoveStateMachine, setConfirmRemoveStateMachine] = useState(false);

  // Branching State Machine state form + edit index
  const [editingSmStateIdx, setEditingSmStateIdx] = useState<number | null>(null);
  const [smStateName, setSmStateName] = useState('');
  const [smTerminal, setSmTerminal] = useState(false);
  const [smGapMin, setSmGapMin] = useState<number | string>(1);
  const [smGapMax, setSmGapMax] = useState<number | string>(5);
  const [smGapDist, setSmGapDist] = useState<string>('UNIFORM');
  const [smTransitions, setSmTransitions] = useState<StateMachineTransitionConfig[]>([]);
  const [smTrTo, setSmTrTo] = useState('');
  const [smTrWeight, setSmTrWeight] = useState<number | string>(50);
  const [smTrWhen, setSmTrWhen] = useState('');

  useEscapeToCancel(editingSmStateIdx != null, resetSmStateForm);

  function updateStateMachine(patch: Partial<StateMachineConfig>) {
    const base: StateMachineConfig = stateMachine ?? {
      stateColumn: columnOptions.find((c) => /status|state|stage|event/i.test(c)) ?? columnOptions[0] ?? 'status',
      initialState: '',
      maxTransitions: 12,
      maxVisitsPerState: 2,
      states: [],
    };
    onUpdateTableConfig({ stateMachine: { ...base, ...patch } });
  }

  function resetSmStateForm() {
    setEditingSmStateIdx(null);
    setSmStateName('');
    setSmTerminal(false);
    setSmGapMin(1);
    setSmGapMax(5);
    setSmGapDist('UNIFORM');
    setSmTransitions([]);
    setSmTrTo('');
    setSmTrWeight(50);
    setSmTrWhen('');
  }

  function startEditSmState(idx: number) {
    const st = (stateMachine?.states ?? [])[idx];
    if (!st) return;
    setEditingSmStateIdx(idx);
    setSmStateName(st.name);
    setSmTerminal(Boolean(st.terminal));
    setSmGapMin(st.dayGapMin ?? 1);
    setSmGapMax(st.dayGapMax ?? 5);
    setSmGapDist(st.dayGapDistribution ?? 'UNIFORM');
    setSmTransitions(st.transitions ? [...st.transitions] : []);
    setSmTrTo('');
    setSmTrWeight(50);
    setSmTrWhen('');
  }

  function addDraftTransition() {
    if (!smTrTo.trim()) return;
    setSmTransitions((prev) => [
      ...prev,
      { to: smTrTo.trim(), weight: Math.max(1, Number(smTrWeight) || 1), when: smTrWhen.trim() || undefined },
    ]);
    setSmTrTo('');
    setSmTrWeight(50);
    setSmTrWhen('');
  }

  function saveSmState() {
    if (!canEdit || !smStateName.trim()) return;
    const gMin = Math.max(0, Number(smGapMin) || 0);
    const gMax = Math.max(gMin, Number(smGapMax) || gMin);
    const prevState = editingSmStateIdx != null ? (stateMachine?.states ?? [])[editingSmStateIdx] : undefined;
    const nextState: StateMachineStateConfig = {
      name: smStateName.trim(),
      terminal: smTerminal || undefined,
      dayGapMin: gMin,
      dayGapMax: gMax,
      dayGapDistribution:
        smGapDist === 'UNIFORM' ? undefined : (smGapDist as StateMachineStateConfig['dayGapDistribution']),
      dayGapMedian: smGapDist === 'UNIFORM' ? undefined : prevState?.dayGapMedian,
      dayGapP90: smGapDist === 'UNIFORM' ? undefined : prevState?.dayGapP90,
      columnOverrides: prevState?.columnOverrides,
      transitions: smTerminal ? [] : smTransitions,
    };
    const currentStates = stateMachine?.states ?? [];
    const nextStates =
      editingSmStateIdx != null
        ? currentStates.map((s, i) => (i === editingSmStateIdx ? nextState : s))
        : [...currentStates, nextState];
    const nextInitial = stateMachine?.initialState || nextStates[0]?.name || nextState.name;
    const effectiveStateCol =
      stateMachine?.stateColumn ||
      columnOptions.find((c) => /status|state|stage|event/i.test(c)) ||
      columnOptions[0] ||
      'status';
    const isFirstState = currentStates.length === 0 && editingSmStateIdx == null;
    updateStateMachine({
      parentTable: stateMachine?.parentTable || drivingParentKey || undefined,
      stateColumn: effectiveStateCol,
      initialState: nextInitial,
      states: nextStates,
    });
    if (isFirstState && autoVerify && onAddInvariant) {
      onAddInvariant({
        name: `Verify state machine on ${tableName}`,
        type: 'STATE_MACHINE',
        table: tableKey,
        stateColumn: effectiveStateCol,
        orderByColumn: stateMachine?.sequenceColumn || undefined,
        monotonicDateColumn: stateMachine?.dateColumn || undefined,
        initialState: nextInitial,
      });
    }
    resetSmStateForm();
  }

  function removeSmState(idx: number) {
    const prev = stateMachine;
    if (!prev) return;
    const nextStates = prev.states.filter((_, i) => i !== idx);
    onUpdateTableConfig({
      stateMachine: nextStates.length > 0 ? { ...prev, states: nextStates } : undefined,
    });
    if (editingSmStateIdx === idx) resetSmStateForm();
    onShowUndoDelete(`Removed state "${prev.states[idx]?.name}"`, { stateMachine: prev });
  }

  const smAnchorCol = parseAnchorParentCol(stateMachine?.anchorDateExpression);

  return (
    <Accordion.Item value="state-machine">
      <Accordion.Control icon={<GitFork size={16} />}>
        <Group gap="xs">
          <Text fw={600} size="sm">
            {RULE_GUIDE_META['state-machine'].title}
          </Text>
          <RuleExamplePopover ruleId="state-machine" />
          {(stateMachine?.states?.length ?? 0) > 0 && (
            <Badge size="xs" color="gray">
              {stateMachine!.states.length} statuses
            </Badge>
          )}
        </Group>
      </Accordion.Control>
      <Accordion.Panel>
        <Stack gap="sm">
          <Text size="xs" c="dimmed">
            Generate realistic branching workflows per parent with weighted transitions, optional parent guards, and
            safe retry loops (e.g. <code>SUBMITTED → IN_REVIEW → APPROVED / REJECTED → APPEALED → IN_REVIEW</code>).
          </Text>

          <Card withBorder p="xs" radius="sm">
            <Stack gap="xs">
              <Group justify="space-between">
                <Text size="xs" fw={600} c="dimmed">
                  1. State Machine Settings
                </Text>
                {canEdit && (stateMachine?.states?.length ?? 0) > 0 && (
                  <Popover
                    opened={confirmRemoveStateMachine}
                    onChange={setConfirmRemoveStateMachine}
                    position="bottom-end"
                    withArrow
                    shadow="md"
                  >
                    <Popover.Target>
                      <Button
                        size="compact-xs"
                        variant="light"
                        color="red"
                        leftSection={<Trash2 size={11} />}
                        onClick={() => setConfirmRemoveStateMachine(true)}
                      >
                        Remove State Machine
                      </Button>
                    </Popover.Target>
                    <Popover.Dropdown p="xs">
                      <Stack gap={6}>
                        <Text size="xs" fw={600}>
                          Remove all {stateMachine!.states.length} states from {tableName}?
                        </Text>
                        <Group justify="flex-end" gap={6}>
                          <Button
                            size="compact-xs"
                            variant="default"
                            onClick={() => setConfirmRemoveStateMachine(false)}
                          >
                            Cancel
                          </Button>
                          <Button
                            size="compact-xs"
                            color="red"
                            onClick={() => {
                              const prev = stateMachine;
                              setConfirmRemoveStateMachine(false);
                              onUpdateTableConfig({ stateMachine: undefined });
                              resetSmStateForm();
                              onShowUndoDelete(`Removed State Machine (${prev?.states.length ?? 0} states)`, {
                                stateMachine: prev,
                              });
                            }}
                          >
                            Remove
                          </Button>
                        </Group>
                      </Stack>
                    </Popover.Dropdown>
                  </Popover>
                )}
              </Group>
              <SimpleGrid cols={{ base: 1, sm: 2 }} spacing="xs">
                <Select
                  size="xs"
                  label="Parent Table"
                  disabled={!canEdit}
                  data={parentTableOptions}
                  value={stateMachine?.parentTable ?? drivingParentKey}
                  onChange={(v) => updateStateMachine({ parentTable: v || undefined })}
                />
                <Select
                  size="xs"
                  label="State / Status Column"
                  disabled={!canEdit}
                  data={columnOptions}
                  value={stateMachine?.stateColumn ?? null}
                  onChange={(v) => updateStateMachine({ stateColumn: v || '' })}
                />
                <Select
                  size="xs"
                  label="Sequence # Column (opt)"
                  clearable
                  disabled={!canEdit}
                  data={columnOptions}
                  value={stateMachine?.sequenceColumn ?? null}
                  onChange={(v) => updateStateMachine({ sequenceColumn: v || undefined })}
                />
                <Select
                  size="xs"
                  label="Event Date Column (opt)"
                  clearable
                  disabled={!canEdit}
                  data={dateColumnOptions}
                  value={stateMachine?.dateColumn ?? null}
                  onChange={(v) => updateStateMachine({ dateColumn: v || undefined })}
                />
              </SimpleGrid>
              <SimpleGrid cols={{ base: 1, sm: 2 }} spacing="xs">
                <Select
                  size="xs"
                  label="Starting Status"
                  disabled={!canEdit}
                  data={(stateMachine?.states ?? []).map((s) => s.name)}
                  placeholder="Add statuses below first"
                  value={stateMachine?.initialState || null}
                  onChange={(v) => updateStateMachine({ initialState: v || '' })}
                />
                <Select
                  size="xs"
                  label="Start Dates From"
                  disabled={!canEdit}
                  data={anchorDropdownData}
                  value={
                    smAnchorCol
                      ? `col::${smAnchorCol}`
                      : !stateMachine?.anchorDateExpression
                        ? '__NONE__'
                        : null
                  }
                  onChange={(v) => {
                    if (!v || v === '__NONE__') updateStateMachine({ anchorDateExpression: undefined });
                    else if (v.startsWith('col::'))
                      updateStateMachine({ anchorDateExpression: `#parent['${v.slice(5)}']` });
                  }}
                />
                <NumberInput
                  size="xs"
                  label="Max Events per Parent"
                  min={1}
                  max={100}
                  disabled={!canEdit}
                  value={stateMachine?.maxTransitions ?? 12}
                  onChange={(v) => updateStateMachine({ maxTransitions: Math.max(1, Number(v) || 12) })}
                />
                <NumberInput
                  size="xs"
                  label="Max Repeats per Status"
                  min={1}
                  max={20}
                  disabled={!canEdit}
                  value={stateMachine?.maxVisitsPerState ?? 2}
                  onChange={(v) => updateStateMachine({ maxVisitsPerState: Math.max(1, Number(v) || 2) })}
                />
              </SimpleGrid>
              <Switch
                size="xs"
                label="Snap event dates to business days (Mon–Fri)"
                disabled={!canEdit}
                checked={Boolean(stateMachine?.businessDaysOnly)}
                onChange={(e) => updateStateMachine({ businessDaysOnly: e.currentTarget.checked })}
              />
            </Stack>
          </Card>

          <div>
            <Text size="xs" fw={600} c="dimmed" mb={6}>
              2. States &amp; Weighted Transitions
            </Text>
            {(stateMachine?.states?.length ?? 0) === 0 ? (
              <Text size="xs" c="dimmed" fs="italic">
                No states defined yet. Add your initial state below (e.g. SUBMITTED).
              </Text>
            ) : (
              <Table withTableBorder fz="xs">
                <Table.Thead>
                  <Table.Tr>
                    <Table.Th>State</Table.Th>
                    <Table.Th>Day Gap</Table.Th>
                    <Table.Th>Next Transitions (Weighted)</Table.Th>
                    {canEdit && <Table.Th w={72} />}
                  </Table.Tr>
                </Table.Thead>
                <Table.Tbody>
                  {stateMachine!.states.map((st, idx) => (
                    <Table.Tr
                      key={idx}
                      bg={editingSmStateIdx === idx ? 'var(--mantine-color-gray-light)' : undefined}
                    >
                      <Table.Td fw={600}>
                        <Group gap={6}>
                          <Text size="xs" fw={600}>
                            {st.name}
                          </Text>
                          {st.name === stateMachine!.initialState && (
                            <Badge size="xs" color="indigo" variant="light">
                              Start
                            </Badge>
                          )}
                          {st.terminal && (
                            <Badge size="xs" color="gray" variant="light">
                              Terminal
                            </Badge>
                          )}
                        </Group>
                      </Table.Td>
                      <Table.Td>
                        +{st.dayGapMin ?? 0}..{st.dayGapMax ?? 0}d
                      </Table.Td>
                      <Table.Td>
                        {st.terminal || !st.transitions?.length ? (
                          <Text size="xs" c="dimmed" fs="italic">
                            Ends walk
                          </Text>
                        ) : (
                          <Group gap={4} wrap="wrap">
                            {st.transitions.map((tr, ti) => (
                              <Badge key={ti} size="xs" variant="light" color="gray">
                                → {tr.to} ({tr.weight ?? 1})
                                {tr.when ? ` if ${formatSpelToPlainEnglish(tr.when)}` : ''}
                              </Badge>
                            ))}
                          </Group>
                        )}
                      </Table.Td>
                      {canEdit && (
                        <Table.Td>
                          <Group gap={2} wrap="nowrap">
                            <Tooltip label="Edit state">
                              <ActionIcon
                                size="xs"
                                variant="subtle"
                                color="gray"
                                onClick={() => startEditSmState(idx)}
                              >
                                <Pencil size={11} />
                              </ActionIcon>
                            </Tooltip>
                            <Tooltip label="Delete state">
                              <ActionIcon
                                className="sdg-danger-hover"
                                size="xs"
                                variant="subtle"
                                color="gray"
                                onClick={() => removeSmState(idx)}
                              >
                                <Trash2 size={11} />
                              </ActionIcon>
                            </Tooltip>
                          </Group>
                        </Table.Td>
                      )}
                    </Table.Tr>
                  ))}
                </Table.Tbody>
              </Table>
            )}
          </div>

          {canEdit && (
            <Card withBorder p="xs" radius="sm">
              <Stack gap="xs">
                <Group justify="space-between">
                  <Text size="xs" fw={600} c={editingSmStateIdx != null ? 'lime.8' : 'dimmed'}>
                    {editingSmStateIdx != null
                      ? `Editing State "${smStateName}"`
                      : '3. Add a State & Outgoing Transitions'}
                  </Text>
                  {editingSmStateIdx != null && (
                    <Button
                      size="compact-xs"
                      variant="light"
                      color="red"
                      leftSection={<X size={11} />}
                      onClick={resetSmStateForm}
                    >
                      Cancel Edit
                    </Button>
                  )}
                </Group>
                <SimpleGrid cols={{ base: 1, sm: 5 }} spacing="xs" style={{ alignItems: 'end' }}>
                  <TextInput
                    size="xs"
                    label="State Name"
                    placeholder="IN_REVIEW"
                    value={smStateName}
                    onChange={(e) => setSmStateName(e.currentTarget.value)}
                  />
                  <NumberInput
                    size="xs"
                    label="Min Days After Prev"
                    min={0}
                    value={smGapMin}
                    onChange={setSmGapMin}
                  />
                  <NumberInput
                    size="xs"
                    label="Max Days After Prev"
                    min={0}
                    value={smGapMax}
                    onChange={setSmGapMax}
                  />
                  <Select
                    size="xs"
                    label={
                      <Group gap={4} display="inline-flex" wrap="nowrap">
                        <span>Gap Curve</span>
                        <RuleExamplePopover ruleId="date-lag-curve" />
                      </Group>
                    }
                    data={DAY_GAP_CURVE_OPTIONS}
                    value={smGapDist}
                    onChange={(v) => setSmGapDist(v ?? 'UNIFORM')}
                  />
                  <Switch
                    size="xs"
                    label="Terminal (End State)"
                    mb={6}
                    checked={smTerminal}
                    onChange={(e) => setSmTerminal(e.currentTarget.checked)}
                  />
                </SimpleGrid>

                {!smTerminal && (
                  <Stack
                    gap={6}
                    p="xs"
                    style={{ border: '1px dashed var(--mantine-color-default-border)', borderRadius: 6 }}
                  >
                    <Text size="xs" fw={600} c="dimmed">
                      Outgoing Transitions from {smStateName || 'this state'}
                    </Text>
                    {smTransitions.length > 0 && (
                      <Group gap={6} wrap="wrap">
                        {smTransitions.map((tr, ti) => (
                          <Badge
                            key={ti}
                            size="sm"
                            variant="light"
                            color="gray"
                            rightSection={
                              <ActionIcon
                                size={14}
                                variant="transparent"
                                color="red"
                                onClick={() => setSmTransitions((prev) => prev.filter((_, i) => i !== ti))}
                              >
                                <X size={10} />
                              </ActionIcon>
                            }
                          >
                            → {tr.to} (wt {tr.weight ?? 1})
                            {tr.when ? ` when ${formatSpelToPlainEnglish(tr.when)}` : ''}
                          </Badge>
                        ))}
                      </Group>
                    )}
                    <Group align="flex-end" gap="xs" wrap="wrap">
                      <TextInput
                        size="xs"
                        label="Target State"
                        placeholder="APPROVED"
                        w={160}
                        value={smTrTo}
                        onChange={(e) => setSmTrTo(e.currentTarget.value)}
                      />
                      <NumberInput
                        size="xs"
                        label="Weight"
                        min={1}
                        w={90}
                        value={smTrWeight}
                        onChange={setSmTrWeight}
                      />
                      <Button
                        size="xs"
                        variant="light"
                        color="gray"
                        leftSection={<Plus size={12} />}
                        disabled={!smTrTo.trim()}
                        onClick={addDraftTransition}
                      >
                        Add Branch
                      </Button>
                    </Group>
                    <VisualConditionBuilder
                      variable="parent"
                      columns={parentColumnOptions}
                      parentSources={parentSources}
                      value={smTrWhen}
                      onChange={setSmTrWhen}
                      label="Optional guard condition for this branch (leave blank for always eligible)"
                      placeholderValue="e.g. 10000"
                    />
                  </Stack>
                )}

                <Group justify="flex-end">
                  <Button
                    size="xs"
                    color={editingSmStateIdx != null ? 'gray' : undefined}
                    leftSection={editingSmStateIdx != null ? <Check size={13} /> : <Plus size={13} />}
                    disabled={!smStateName.trim()}
                    onClick={saveSmState}
                  >
                    {editingSmStateIdx != null ? 'Update State' : 'Add State'}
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
