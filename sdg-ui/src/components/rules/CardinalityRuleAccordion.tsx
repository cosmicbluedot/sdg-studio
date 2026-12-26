import {
  Badge,
  Button,
  Card,
  Group,
  NumberInput,
  Select,
  SimpleGrid,
  Stack,
  Table,
  Text,
  TextInput,
} from '@mantine/core';
import { Check, GitBranch, Plus } from 'lucide-react';
import { useState } from 'react';
import type { BusinessInvariantConfig, ColumnRuleConfig, ParentCardinalityRuleConfig, TableConfig } from '../../types';
import { withStableKeys } from '../../utils/listKeys';
import { RuleExamplePopover } from '../RuleExamplePopover';
import { formatSpelToPlainEnglish, type ParentColumnSource, VisualConditionBuilder } from '../VisualConditionBuilder';
import {
  RuleFormHeader,
  RuleRowActions,
  RuleSectionFrame,
  type UndoDeleteNotifier,
  useEscapeToCancel,
} from './ruleAccordionShared';

interface CardinalityRuleAccordionProps {
  frameless?: boolean;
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
  frameless,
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
    <RuleSectionFrame
      frameless={frameless}
      value="cardinality"
      icon={<GitBranch size={16} />}
      ruleId="cardinality"
      badge={
        pcrRules.length > 0 ? (
          <Badge size="xs" color="indigo">
            {pcrRules.length}
          </Badge>
        ) : undefined
      }
    >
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
    </RuleSectionFrame>
  );
}
