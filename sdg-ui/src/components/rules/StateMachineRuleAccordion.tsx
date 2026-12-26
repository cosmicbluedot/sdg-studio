import { ActionIcon, Badge, Group, Stack, Table, Text, Tooltip } from '@mantine/core';
import { GitFork, Pencil, Trash2 } from 'lucide-react';
import { useState } from 'react';
import type {
  BusinessInvariantConfig,
  StateMachineConfig,
  StateMachineStateConfig,
  StateMachineTransitionConfig,
  TableConfig,
} from '../../types';
import { withStableKeys } from '../../utils/listKeys';
import { formatSpelToPlainEnglish, type ParentColumnSource } from '../VisualConditionBuilder';
import { RuleSectionFrame, type UndoDeleteNotifier, useEscapeToCancel } from './ruleAccordionShared';
import { StateMachineSettingsCard, StateMachineStateForm } from './StateMachineStateForm';

interface StateMachineRuleAccordionProps {
  frameless?: boolean;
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
  frameless,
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

  function resetTransitionDraft() {
    setSmTrTo('');
    setSmTrWeight(50);
    setSmTrWhen('');
  }

  function resetSmStateForm() {
    setEditingSmStateIdx(null);
    setSmStateName('');
    setSmTerminal(false);
    setSmGapMin(1);
    setSmGapMax(5);
    setSmGapDist('UNIFORM');
    setSmTransitions([]);
    resetTransitionDraft();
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
    resetTransitionDraft();
  }

  function addDraftTransition() {
    if (!smTrTo.trim()) return;
    setSmTransitions((prev) => [
      ...prev,
      { to: smTrTo.trim(), weight: Math.max(1, Number(smTrWeight) || 1), when: smTrWhen.trim() || undefined },
    ]);
    resetTransitionDraft();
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

  function handleRemoveAllStates() {
    const prev = stateMachine;
    onUpdateTableConfig({ stateMachine: undefined });
    resetSmStateForm();
    onShowUndoDelete(`Removed State Machine (${prev?.states.length ?? 0} states)`, { stateMachine: prev });
  }

  const smStates = stateMachine?.states ?? [];

  return (
    <RuleSectionFrame
      frameless={frameless}
      value="state-machine"
      icon={<GitFork size={16} />}
      ruleId="state-machine"
      badge={
        smStates.length > 0 ? (
          <Badge size="xs" color="gray">
            {smStates.length} statuses
          </Badge>
        ) : undefined
      }
    >
      <Stack gap="sm">
        <Text size="xs" c="dimmed">
          Generate realistic branching workflows per parent with weighted transitions, optional parent guards, and safe
          retry loops (e.g. <code>SUBMITTED → IN_REVIEW → APPROVED / REJECTED → APPEALED → IN_REVIEW</code>).
        </Text>

        <StateMachineSettingsCard
          tableName={tableName}
          stateMachine={stateMachine}
          canEdit={canEdit}
          parentTableOptions={parentTableOptions}
          drivingParentKey={drivingParentKey}
          columnOptions={columnOptions}
          dateColumnOptions={dateColumnOptions}
          anchorDropdownData={anchorDropdownData}
          onUpdate={updateStateMachine}
          onRemoveAll={handleRemoveAllStates}
        />

        <div>
          <Text size="xs" fw={600} c="dimmed" mb={6}>
            2. States &amp; Weighted Transitions
          </Text>
          {smStates.length === 0 ? (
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
                {withStableKeys(stateMachine!.states, (st) => st.name).map(({ item: st, key, index: idx }) => (
                  <Table.Tr key={key} bg={editingSmStateIdx === idx ? 'var(--mantine-color-gray-light)' : undefined}>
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
                          {withStableKeys(st.transitions, (tr) => `${tr.to}|${tr.weight ?? 1}|${tr.when ?? ''}`).map(
                            ({ item: tr, key: trKey }) => (
                              <Badge key={trKey} size="xs" variant="light" color="gray">
                                → {tr.to} ({tr.weight ?? 1}){tr.when ? ` if ${formatSpelToPlainEnglish(tr.when)}` : ''}
                              </Badge>
                            )
                          )}
                        </Group>
                      )}
                    </Table.Td>
                    {canEdit && (
                      <Table.Td>
                        <Group gap={2} wrap="nowrap">
                          <Tooltip label="Edit state">
                            <ActionIcon
                              size="sm"
                              variant="subtle"
                              color="gray"
                              aria-label="Edit state"
                              onClick={() => startEditSmState(idx)}
                            >
                              <Pencil size={11} />
                            </ActionIcon>
                          </Tooltip>
                          <Tooltip label="Delete state">
                            <ActionIcon
                              className="sdg-danger-hover"
                              size="sm"
                              variant="subtle"
                              color="gray"
                              aria-label="Delete state"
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
          <StateMachineStateForm
            editingIdx={editingSmStateIdx}
            stateName={smStateName}
            onStateNameChange={setSmStateName}
            terminal={smTerminal}
            onTerminalChange={setSmTerminal}
            gapMin={smGapMin}
            onGapMinChange={setSmGapMin}
            gapMax={smGapMax}
            onGapMaxChange={setSmGapMax}
            gapDist={smGapDist}
            onGapDistChange={setSmGapDist}
            transitions={smTransitions}
            onRemoveTransition={(ti) => setSmTransitions((prev) => prev.filter((_, i) => i !== ti))}
            trTo={smTrTo}
            onTrToChange={setSmTrTo}
            trWeight={smTrWeight}
            onTrWeightChange={setSmTrWeight}
            trWhen={smTrWhen}
            onTrWhenChange={setSmTrWhen}
            parentColumnOptions={parentColumnOptions}
            parentSources={parentSources}
            onAddBranch={addDraftTransition}
            onCancelEdit={resetSmStateForm}
            onSaveState={saveSmState}
          />
        )}
      </Stack>
    </RuleSectionFrame>
  );
}
