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
import {
  ArrowDown,
  ArrowUp,
  Check,
  Pencil,
  Plus,
  Trash2,
  Workflow,
  X,
} from 'lucide-react';
import type {
  LifecycleChainConfig,
  LifecycleStepConfig,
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

interface LifecycleRuleAccordionProps {
  lifecycle?: LifecycleChainConfig;
  canEdit: boolean;
  parentTableOptions: string[];
  drivingParentKey: string | null;
  columnOptions: string[];
  dateColumnOptions: string[];
  parentColumnOptions: string[];
  parentSources: ParentColumnSource[];
  anchorDropdownData: { value: string; label: string }[];
  onUpdateTableConfig: (patch: Partial<TableConfig>) => void;
  onShowUndoDelete: UndoDeleteNotifier;
}

export function LifecycleRuleAccordion({
  lifecycle,
  canEdit,
  parentTableOptions,
  drivingParentKey,
  columnOptions,
  dateColumnOptions,
  parentColumnOptions,
  parentSources,
  anchorDropdownData,
  onUpdateTableConfig,
  onShowUndoDelete,
}: LifecycleRuleAccordionProps) {
  const [confirmRemoveLifecycle, setConfirmRemoveLifecycle] = useState(false);

  // Lifecycle Step form + edit index
  const [editingStepIdx, setEditingStepIdx] = useState<number | null>(null);
  const [stepName, setStepName] = useState('');
  const [stepWhen, setStepWhen] = useState('');
  const [stepMin, setStepMin] = useState<number | string>(1);
  const [stepMax, setStepMax] = useState<number | string>(1);
  const [stepProb, setStepProb] = useState<number | string>('');
  const [stepGapMin, setStepGapMin] = useState<number | string>(0);
  const [stepGapMax, setStepGapMax] = useState<number | string>(30);
  const [stepGapDist, setStepGapDist] = useState<string>('UNIFORM');
  const [stepOvCol, setStepOvCol] = useState<string | null>(null);
  const [stepOvVal, setStepOvVal] = useState('');

  useEscapeToCancel(editingStepIdx != null, resetStepForm);

  function updateLifecycle(patch: Partial<LifecycleChainConfig>) {
    const base: LifecycleChainConfig = lifecycle ?? { steps: [] };
    onUpdateTableConfig({ lifecycleChain: { ...base, ...patch } });
  }

  function resetStepForm() {
    setEditingStepIdx(null);
    setStepName('');
    setStepWhen('');
    setStepMin(1);
    setStepMax(1);
    setStepProb('');
    setStepGapMin(0);
    setStepGapMax(30);
    setStepGapDist('UNIFORM');
    setStepOvCol(null);
    setStepOvVal('');
  }

  function startEditStep(idx: number) {
    if (!lifecycle) return;
    const s = lifecycle.steps[idx];
    setEditingStepIdx(idx);
    setStepName(s.name ?? '');
    setStepWhen(s.when ?? '');
    setStepMin(s.minCount);
    setStepMax(s.maxCount);
    setStepProb(s.probability != null ? Math.round(s.probability * 100) : '');
    setStepGapMin(s.dayGapMin ?? 0);
    setStepGapMax(s.dayGapMax ?? 30);
    setStepGapDist(s.dayGapDistribution ?? 'UNIFORM');
    const firstOv = s.columnOverrides ? Object.entries(s.columnOverrides)[0] : undefined;
    setStepOvCol(firstOv ? firstOv[0] : null);
    setStepOvVal(firstOv ? String(firstOv[1].constantValue ?? '') : '');
  }

  function saveLifecycleStep() {
    if (!canEdit) return;
    const prevOverrides =
      editingStepIdx != null && lifecycle?.steps[editingStepIdx]?.columnOverrides
        ? { ...lifecycle.steps[editingStepIdx].columnOverrides }
        : {};
    if (stepOvCol && stepOvVal.trim()) {
      prevOverrides[stepOvCol] = { type: 'CONSTANT', constantValue: stepOvVal.trim() };
    }
    const prevStep = editingStepIdx != null ? lifecycle?.steps[editingStepIdx] : undefined;
    const next: LifecycleStepConfig = {
      name:
        stepName.trim() || `Step ${editingStepIdx != null ? editingStepIdx + 1 : (lifecycle?.steps?.length ?? 0) + 1}`,
      when: stepWhen.trim() || undefined,
      minCount: Number(stepMin) || 0,
      maxCount: Math.max(Number(stepMin) || 0, Number(stepMax) || 0),
      probability: stepProb !== '' ? Math.min(1, Math.max(0, Number(stepProb) / 100)) : undefined,
      dayGapMin: Number(stepGapMin) || 0,
      dayGapMax: Math.max(Number(stepGapMin) || 0, Number(stepGapMax) || 0),
      dayGapDistribution:
        stepGapDist === 'UNIFORM' ? undefined : (stepGapDist as LifecycleStepConfig['dayGapDistribution']),
      dayGapMedian: stepGapDist === 'UNIFORM' ? undefined : prevStep?.dayGapMedian,
      dayGapP90: stepGapDist === 'UNIFORM' ? undefined : prevStep?.dayGapP90,
      columnOverrides: Object.keys(prevOverrides).length > 0 ? prevOverrides : undefined,
    };
    const steps = lifecycle?.steps ?? [];
    const updatedSteps =
      editingStepIdx != null ? steps.map((item, i) => (i === editingStepIdx ? next : item)) : [...steps, next];
    updateLifecycle({
      parentTable: lifecycle?.parentTable || drivingParentKey || undefined,
      steps: updatedSteps,
    });
    resetStepForm();
  }

  function moveLifecycleStep(idx: number, delta: -1 | 1) {
    if (!lifecycle) return;
    const target = idx + delta;
    if (target < 0 || target >= lifecycle.steps.length) return;
    const copy = [...lifecycle.steps];
    const [moved] = copy.splice(idx, 1);
    copy.splice(target, 0, moved);
    updateLifecycle({ steps: copy });
  }

  function removeLifecycleStep(idx: number) {
    if (!lifecycle) return;
    const prev = lifecycle;
    const removed = lifecycle.steps[idx];
    const remaining = lifecycle.steps.filter((_, i) => i !== idx);
    onUpdateTableConfig({
      lifecycleChain: remaining.length > 0 ? { ...lifecycle, steps: remaining } : undefined,
    });
    if (editingStepIdx === idx) resetStepForm();
    onShowUndoDelete(`Removed step "${removed?.name || `Step ${idx + 1}`}"`, { lifecycleChain: prev });
  }

  const anchorParentCol = parseAnchorParentCol(lifecycle?.anchorDateExpression);
  const anchorDropdownValue = anchorParentCol
    ? `col::${anchorParentCol}`
    : !lifecycle?.anchorDateExpression
      ? '__NONE__'
      : null;

  return (
    <Accordion.Item value="lifecycle">
      <Accordion.Control icon={<Workflow size={16} />}>
        <Group gap="xs">
          <Text fw={600} size="sm">
            {RULE_GUIDE_META.lifecycle.title}
          </Text>
          <RuleExamplePopover ruleId="lifecycle" />
          {(lifecycle?.steps?.length ?? 0) > 0 && (
            <Badge size="xs" variant="light" color="indigo">
              {lifecycle!.steps.length} steps
            </Badge>
          )}
        </Group>
      </Accordion.Control>
      <Accordion.Panel>
        <Stack gap="sm">
          {/* Top: Lifecycle Chain Settings in its own clear bordered card */}
          <Card withBorder p="xs" radius="sm">
            <Stack gap="xs">
              <Group justify="space-between">
                <Text size="xs" fw={600} c="dimmed">
                  1. Lifecycle Timeline Settings
                </Text>
                {canEdit && lifecycle && (
                  <Popover
                    opened={confirmRemoveLifecycle}
                    onChange={setConfirmRemoveLifecycle}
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
                        onClick={() => setConfirmRemoveLifecycle(true)}
                      >
                        Remove Entire Lifecycle
                      </Button>
                    </Popover.Target>
                    <Popover.Dropdown p="xs">
                      <Stack gap={6}>
                        <Text size="xs" fw={600}>
                          Remove all {lifecycle.steps.length} lifecycle step{lifecycle.steps.length === 1 ? '' : 's'}?
                        </Text>
                        <Group justify="flex-end" gap={6}>
                          <Button
                            size="compact-xs"
                            variant="default"
                            onClick={() => setConfirmRemoveLifecycle(false)}
                          >
                            Cancel
                          </Button>
                          <Button
                            size="compact-xs"
                            color="red"
                            onClick={() => {
                              const prev = lifecycle;
                              setConfirmRemoveLifecycle(false);
                              onUpdateTableConfig({ lifecycleChain: undefined });
                              onShowUndoDelete(`Removed Ordered Lifecycle (${prev.steps.length} steps)`, {
                                lifecycleChain: prev,
                              });
                            }}
                          >
                            Delete All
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
                  value={lifecycle?.parentTable || drivingParentKey}
                  onChange={(v) => updateLifecycle({ parentTable: v || undefined })}
                />
                <Select
                  size="xs"
                  label="Sequence # Column"
                  clearable
                  disabled={!canEdit}
                  data={columnOptions}
                  value={lifecycle?.sequenceColumn ?? null}
                  onChange={(v) => updateLifecycle({ sequenceColumn: v || undefined })}
                />
                <Select
                  size="xs"
                  label="Increasing Event Date Column"
                  clearable
                  disabled={!canEdit}
                  data={dateColumnOptions}
                  value={lifecycle?.dateColumn ?? null}
                  onChange={(v) => updateLifecycle({ dateColumn: v || undefined })}
                />
                <Select
                  size="xs"
                  label="Start Event Dates From"
                  description="Step 1 begins on or after this date"
                  disabled={!canEdit}
                  data={anchorDropdownData}
                  value={anchorDropdownValue}
                  placeholder={lifecycle?.anchorDateExpression || 'Pick parent date column'}
                  onChange={(v) => {
                    if (!v || v === '__NONE__') {
                      updateLifecycle({ anchorDateExpression: undefined });
                    } else if (v.startsWith('col::')) {
                      updateLifecycle({ anchorDateExpression: `#parent['${v.slice(5)}']` });
                    }
                  }}
                />
              </SimpleGrid>
              <Switch
                size="xs"
                label="Snap lifecycle dates to business days (Mon–Fri)"
                disabled={!canEdit}
                checked={Boolean(lifecycle?.businessDaysOnly)}
                onChange={(e) => updateLifecycle({ businessDaysOnly: e.currentTarget.checked })}
              />
            </Stack>
          </Card>

          {/* Middle: Ordered Steps Table with Up/Down, Edit, Delete */}
          <div>
            <Text size="xs" fw={600} c="dimmed" mb={6}>
              2. Ordered Steps (Executed Top-to-Bottom per Parent)
            </Text>
            {(lifecycle?.steps?.length ?? 0) === 0 ? (
              <Text size="xs" c="dimmed" fs="italic">
                No steps defined yet. Add Step 1 below (e.g. CREATED).
              </Text>
            ) : (
              <Table withTableBorder fz="xs">
                <Table.Thead>
                  <Table.Tr>
                    <Table.Th>Order &amp; Step</Table.Th>
                    <Table.Th>Only When</Table.Th>
                    <Table.Th>Count</Table.Th>
                    <Table.Th>Day Gap</Table.Th>
                    <Table.Th>Column Values</Table.Th>
                    {canEdit && <Table.Th w={116} />}
                  </Table.Tr>
                </Table.Thead>
                <Table.Tbody>
                  {lifecycle!.steps.map((s, idx) => (
                    <Table.Tr
                      key={idx}
                      bg={editingStepIdx === idx ? 'var(--mantine-color-indigo-light)' : undefined}
                    >
                      <Table.Td fw={600}>
                        <Badge size="xs" variant="light" color="indigo" mr={6}>
                          {idx + 1}
                        </Badge>
                        {s.name || `Step ${idx + 1}`}
                      </Table.Td>
                      <Table.Td>{formatSpelToPlainEnglish(s.when)}</Table.Td>
                      <Table.Td>
                        {s.minCount}–{s.maxCount}
                        {s.probability != null ? ` (${Math.round(s.probability * 100)}%)` : ''}
                      </Table.Td>
                      <Table.Td>
                        +{s.dayGapMin ?? 0}..{s.dayGapMax ?? 30}d
                      </Table.Td>
                      <Table.Td>
                        {s.columnOverrides
                          ? Object.entries(s.columnOverrides)
                              .map(([k, v]) => `${k}=${v.constantValue ?? v.type}`)
                              .join(', ')
                          : '—'}
                      </Table.Td>
                      {canEdit && (
                        <Table.Td>
                          <Group gap={2} wrap="nowrap">
                            <Tooltip label="Move step up">
                              <ActionIcon
                                size="xs"
                                variant="subtle"
                                color="gray"
                                disabled={idx === 0}
                                onClick={() => moveLifecycleStep(idx, -1)}
                              >
                                <ArrowUp size={11} />
                              </ActionIcon>
                            </Tooltip>
                            <Tooltip label="Move step down">
                              <ActionIcon
                                size="xs"
                                variant="subtle"
                                color="gray"
                                disabled={idx === lifecycle!.steps.length - 1}
                                onClick={() => moveLifecycleStep(idx, 1)}
                              >
                                <ArrowDown size={11} />
                              </ActionIcon>
                            </Tooltip>
                            <Tooltip label="Edit step">
                              <ActionIcon
                                size="xs"
                                variant="subtle"
                                color="indigo"
                                onClick={() => startEditStep(idx)}
                              >
                                <Pencil size={11} />
                              </ActionIcon>
                            </Tooltip>
                            <Tooltip label="Delete step">
                              <ActionIcon
                                className="sdg-danger-hover"
                                size="xs"
                                variant="subtle"
                                color="gray"
                                onClick={() => removeLifecycleStep(idx)}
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

          {/* Bottom: Add / Edit Step Form */}
          {canEdit && (
            <Card withBorder p="xs" radius="sm">
              <Stack gap="xs">
                <Group justify="space-between">
                  <Text size="xs" fw={600} c={editingStepIdx != null ? 'teal' : 'dimmed'}>
                    {editingStepIdx != null ? `Editing Step #${editingStepIdx + 1}` : '3. Add a New Lifecycle Step'}
                  </Text>
                  {editingStepIdx != null && (
                    <Button
                      size="compact-xs"
                      variant="light"
                      color="red"
                      leftSection={<X size={11} />}
                      onClick={resetStepForm}
                    >
                      Cancel Edit
                    </Button>
                  )}
                </Group>
                <VisualConditionBuilder
                  variable="parent"
                  columns={parentColumnOptions}
                  parentSources={parentSources}
                  value={stepWhen}
                  onChange={setStepWhen}
                  label="Optional parent condition (leave blank to run for every parent)"
                  placeholderValue="e.g. CHURNED"
                />
                <SimpleGrid cols={{ base: 1, sm: 6 }} spacing="xs" style={{ alignItems: 'end' }}>
                  <TextInput
                    size="xs"
                    label="Step Name"
                    placeholder="Account Created"
                    value={stepName}
                    onChange={(e) => setStepName(e.currentTarget.value)}
                  />
                  <NumberInput size="xs" label="Min Count" min={0} value={stepMin} onChange={setStepMin} />
                  <NumberInput size="xs" label="Max Count" min={0} value={stepMax} onChange={setStepMax} />
                  <NumberInput
                    size="xs"
                    label="Min Days After Prev"
                    min={0}
                    value={stepGapMin}
                    onChange={setStepGapMin}
                  />
                  <NumberInput
                    size="xs"
                    label="Max Days After Prev"
                    min={0}
                    value={stepGapMax}
                    onChange={setStepGapMax}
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
                    value={stepGapDist}
                    onChange={(v) => setStepGapDist(v ?? 'UNIFORM')}
                  />
                </SimpleGrid>
                <Group align="flex-end" gap="xs">
                  <NumberInput
                    size="xs"
                    label="Chance to Occur (%, opt)"
                    placeholder="100"
                    w={160}
                    min={0}
                    max={100}
                    suffix="%"
                    value={stepProb}
                    onChange={setStepProb}
                  />
                  <Select
                    size="xs"
                    label="Set Column"
                    clearable
                    data={columnOptions}
                    value={stepOvCol}
                    onChange={setStepOvCol}
                    style={{ flex: 1 }}
                  />
                  <TextInput
                    size="xs"
                    label="To Value"
                    placeholder="CREATED"
                    value={stepOvVal}
                    onChange={(e) => setStepOvVal(e.currentTarget.value)}
                    style={{ flex: 1 }}
                  />
                  <Button
                    size="xs"
                    color={editingStepIdx != null ? 'teal' : undefined}
                    leftSection={editingStepIdx != null ? <Check size={13} /> : <Plus size={13} />}
                    onClick={saveLifecycleStep}
                  >
                    {editingStepIdx != null ? 'Update Step' : 'Add Step'}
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
