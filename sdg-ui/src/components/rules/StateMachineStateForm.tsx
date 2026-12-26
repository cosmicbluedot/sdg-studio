import {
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
  Text,
  TextInput,
} from '@mantine/core';
import { Check, Plus, Trash2, X } from 'lucide-react';
import { useState } from 'react';
import type { StateMachineConfig, StateMachineTransitionConfig } from '../../types';
import { withStableKeys } from '../../utils/listKeys';
import { RuleExamplePopover } from '../RuleExamplePopover';
import { formatSpelToPlainEnglish, type ParentColumnSource, VisualConditionBuilder } from '../VisualConditionBuilder';
import { DAY_GAP_CURVE_OPTIONS, parseAnchorParentCol } from './ruleAccordionShared';

export interface StateMachineSettingsCardProps {
  tableName: string;
  stateMachine?: StateMachineConfig;
  canEdit: boolean;
  parentTableOptions: string[];
  drivingParentKey: string | null;
  columnOptions: string[];
  dateColumnOptions: string[];
  anchorDropdownData: { value: string; label: string }[];
  onUpdate: (patch: Partial<StateMachineConfig>) => void;
  onRemoveAll: () => void;
}

export function StateMachineSettingsCard({
  tableName,
  stateMachine,
  canEdit,
  parentTableOptions,
  drivingParentKey,
  columnOptions,
  dateColumnOptions,
  anchorDropdownData,
  onUpdate,
  onRemoveAll,
}: StateMachineSettingsCardProps) {
  const [confirmRemove, setConfirmRemove] = useState(false);
  const smStates = stateMachine?.states ?? [];
  const smAnchorCol = parseAnchorParentCol(stateMachine?.anchorDateExpression);

  return (
    <Card withBorder p="xs" radius="sm">
      <Stack gap="xs">
        <Group justify="space-between">
          <Text size="xs" fw={600} c="dimmed">
            1. State Machine Settings
          </Text>
          {canEdit && smStates.length > 0 && (
            <Popover opened={confirmRemove} onChange={setConfirmRemove} position="bottom-end" withArrow shadow="md">
              <Popover.Target>
                <Button
                  size="compact-xs"
                  variant="light"
                  color="red"
                  leftSection={<Trash2 size={11} />}
                  onClick={() => setConfirmRemove(true)}
                >
                  Remove State Machine
                </Button>
              </Popover.Target>
              <Popover.Dropdown p="xs">
                <Stack gap={6}>
                  <Text size="xs" fw={600}>
                    Remove all {smStates.length} states from {tableName}?
                  </Text>
                  <Group justify="flex-end" gap={6}>
                    <Button size="compact-xs" variant="default" onClick={() => setConfirmRemove(false)}>
                      Cancel
                    </Button>
                    <Button
                      size="compact-xs"
                      color="red"
                      onClick={() => {
                        setConfirmRemove(false);
                        onRemoveAll();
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
            onChange={(v) => onUpdate({ parentTable: v || undefined })}
          />
          <Select
            size="xs"
            label="State / Status Column"
            disabled={!canEdit}
            data={columnOptions}
            value={stateMachine?.stateColumn ?? null}
            onChange={(v) => onUpdate({ stateColumn: v || '' })}
          />
          <Select
            size="xs"
            label="Sequence # Column (opt)"
            clearable
            disabled={!canEdit}
            data={columnOptions}
            value={stateMachine?.sequenceColumn ?? null}
            onChange={(v) => onUpdate({ sequenceColumn: v || undefined })}
          />
          <Select
            size="xs"
            label="Event Date Column (opt)"
            clearable
            disabled={!canEdit}
            data={dateColumnOptions}
            value={stateMachine?.dateColumn ?? null}
            onChange={(v) => onUpdate({ dateColumn: v || undefined })}
          />
          <Select
            size="xs"
            label="Starting Status"
            disabled={!canEdit}
            data={smStates.map((s) => s.name)}
            placeholder="Add statuses below first"
            value={stateMachine?.initialState || null}
            onChange={(v) => onUpdate({ initialState: v || '' })}
          />
          <Select
            size="xs"
            label="Start Dates From"
            disabled={!canEdit}
            data={anchorDropdownData}
            value={smAnchorCol ? `col::${smAnchorCol}` : !stateMachine?.anchorDateExpression ? '__NONE__' : null}
            onChange={(v) => {
              if (!v || v === '__NONE__') onUpdate({ anchorDateExpression: undefined });
              else if (v.startsWith('col::')) onUpdate({ anchorDateExpression: `#parent['${v.slice(5)}']` });
            }}
          />
          <NumberInput
            size="xs"
            label="Max Events per Parent"
            min={1}
            max={100}
            disabled={!canEdit}
            value={stateMachine?.maxTransitions ?? 12}
            onChange={(v) => onUpdate({ maxTransitions: Math.max(1, Number(v) || 12) })}
          />
          <NumberInput
            size="xs"
            label="Max Repeats per Status"
            min={1}
            max={20}
            disabled={!canEdit}
            value={stateMachine?.maxVisitsPerState ?? 2}
            onChange={(v) => onUpdate({ maxVisitsPerState: Math.max(1, Number(v) || 2) })}
          />
        </SimpleGrid>
        <Switch
          size="xs"
          label="Snap event dates to business days (Mon–Fri)"
          disabled={!canEdit}
          checked={Boolean(stateMachine?.businessDaysOnly)}
          onChange={(e) => onUpdate({ businessDaysOnly: e.currentTarget.checked })}
        />
      </Stack>
    </Card>
  );
}

export interface StateMachineStateFormProps {
  editingIdx: number | null;
  stateName: string;
  onStateNameChange: (val: string) => void;
  terminal: boolean;
  onTerminalChange: (val: boolean) => void;
  gapMin: number | string;
  onGapMinChange: (val: number | string) => void;
  gapMax: number | string;
  onGapMaxChange: (val: number | string) => void;
  gapDist: string;
  onGapDistChange: (val: string) => void;
  transitions: StateMachineTransitionConfig[];
  onRemoveTransition: (idx: number) => void;
  trTo: string;
  onTrToChange: (val: string) => void;
  trWeight: number | string;
  onTrWeightChange: (val: number | string) => void;
  trWhen: string;
  onTrWhenChange: (val: string) => void;
  parentColumnOptions: string[];
  parentSources: ParentColumnSource[];
  onAddBranch: () => void;
  onCancelEdit: () => void;
  onSaveState: () => void;
}

export function StateMachineStateForm({
  editingIdx,
  stateName,
  onStateNameChange,
  terminal,
  onTerminalChange,
  gapMin,
  onGapMinChange,
  gapMax,
  onGapMaxChange,
  gapDist,
  onGapDistChange,
  transitions,
  onRemoveTransition,
  trTo,
  onTrToChange,
  trWeight,
  onTrWeightChange,
  trWhen,
  onTrWhenChange,
  parentColumnOptions,
  parentSources,
  onAddBranch,
  onCancelEdit,
  onSaveState,
}: StateMachineStateFormProps) {
  return (
    <Card withBorder p="xs" radius="sm">
      <Stack gap="xs">
        <Group justify="space-between">
          <Text size="xs" fw={600} c={editingIdx != null ? 'lime.8' : 'dimmed'}>
            {editingIdx != null ? `Editing State "${stateName}"` : '3. Add a State & Outgoing Transitions'}
          </Text>
          {editingIdx != null && (
            <Button size="compact-xs" variant="light" color="red" leftSection={<X size={11} />} onClick={onCancelEdit}>
              Cancel Edit
            </Button>
          )}
        </Group>
        <SimpleGrid cols={{ base: 1, sm: 5 }} spacing="xs" style={{ alignItems: 'end' }}>
          <TextInput
            size="xs"
            label="State Name"
            placeholder="IN_REVIEW"
            value={stateName}
            onChange={(e) => onStateNameChange(e.currentTarget.value)}
          />
          <NumberInput size="xs" label="Min Days After Prev" min={0} value={gapMin} onChange={onGapMinChange} />
          <NumberInput size="xs" label="Max Days After Prev" min={0} value={gapMax} onChange={onGapMaxChange} />
          <Select
            size="xs"
            label={
              <Group gap={4} display="inline-flex" wrap="nowrap">
                <span>Gap Curve</span>
                <RuleExamplePopover ruleId="date-lag-curve" />
              </Group>
            }
            data={DAY_GAP_CURVE_OPTIONS}
            value={gapDist}
            onChange={(v) => onGapDistChange(v ?? 'UNIFORM')}
          />
          <Switch
            size="xs"
            label="Terminal (End State)"
            mb={6}
            checked={terminal}
            onChange={(e) => onTerminalChange(e.currentTarget.checked)}
          />
        </SimpleGrid>

        {!terminal && (
          <Stack gap={6} p="xs" style={{ border: '1px dashed var(--sdg-border)', borderRadius: 6 }}>
            <Text size="xs" fw={600} c="dimmed">
              Outgoing Transitions from {stateName || 'this state'}
            </Text>
            {transitions.length > 0 && (
              <Group gap={6} wrap="wrap">
                {withStableKeys(transitions, (tr) => `${tr.to}|${tr.weight ?? 1}|${tr.when ?? ''}`).map(
                  ({ item: tr, key: trKey, index: ti }) => (
                    <Badge
                      key={trKey}
                      size="sm"
                      variant="light"
                      color="gray"
                      styles={{ root: { minHeight: 24, paddingInlineEnd: 2 } }}
                      rightSection={
                        <ActionIcon
                          size={24}
                          variant="transparent"
                          color="red"
                          aria-label={`Remove transition to ${tr.to}`}
                          onClick={() => onRemoveTransition(ti)}
                        >
                          <X size={11} aria-hidden="true" />
                        </ActionIcon>
                      }
                    >
                      → {tr.to} (wt {tr.weight ?? 1}){tr.when ? ` when ${formatSpelToPlainEnglish(tr.when)}` : ''}
                    </Badge>
                  )
                )}
              </Group>
            )}
            <Group align="flex-end" gap="xs" wrap="wrap">
              <TextInput
                size="xs"
                label="Target State"
                placeholder="APPROVED"
                w={160}
                value={trTo}
                onChange={(e) => onTrToChange(e.currentTarget.value)}
              />
              <NumberInput size="xs" label="Weight" min={1} w={90} value={trWeight} onChange={onTrWeightChange} />
              <Button
                size="xs"
                variant="light"
                color="gray"
                leftSection={<Plus size={12} />}
                disabled={!trTo.trim()}
                onClick={onAddBranch}
              >
                Add Branch
              </Button>
            </Group>
            <VisualConditionBuilder
              variable="parent"
              columns={parentColumnOptions}
              parentSources={parentSources}
              value={trWhen}
              onChange={onTrWhenChange}
              label="Optional guard condition for this branch (leave blank for always eligible)"
              placeholderValue="e.g. 10000"
            />
          </Stack>
        )}

        <Group justify="flex-end">
          <Button
            size="xs"
            color={editingIdx != null ? 'gray' : undefined}
            leftSection={editingIdx != null ? <Check size={13} /> : <Plus size={13} />}
            disabled={!stateName.trim()}
            onClick={onSaveState}
          >
            {editingIdx != null ? 'Update State' : 'Add State'}
          </Button>
        </Group>
      </Stack>
    </Card>
  );
}
