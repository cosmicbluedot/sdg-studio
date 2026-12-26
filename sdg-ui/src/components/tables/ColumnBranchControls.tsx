import {
  ActionIcon,
  Badge,
  Button,
  Card,
  Group,
  NumberInput,
  Select,
  SimpleGrid,
  Stack,
  Text,
  TextInput,
} from '@mantine/core';
import { Plus, Trash2 } from 'lucide-react';
import type {
  ColumnDef,
  ColumnRuleConfig,
  ConditionalBranchConfig,
  TableDef,
  WeightedVariantConfig,
} from '../../types';
import { useStableRowIds } from '../../utils/listKeys';
import { VisualConditionBuilder } from '../VisualConditionBuilder';
import { BRANCH_SUBRULE_OPTIONS, buildFakerSelectData, MIX_SUBRULE_OPTIONS } from './datePreview';

export { defaultTieredBrackets, TieredBracketControls } from './TieredBracketControls';

export function isDateColumn(col: ColumnDef): boolean {
  return col.logicalType === 'DATE' || col.logicalType === 'TIMESTAMP';
}

export function defaultRangeRule(col: ColumnDef): ColumnRuleConfig {
  return isDateColumn(col)
    ? { type: 'RANGE', startDate: 'TODAY-30d', endDate: 'TODAY' }
    : { type: 'RANGE', min: 0, max: 100 };
}

export function defaultWeightedMixVariants(col: ColumnDef): WeightedVariantConfig[] {
  const isDate = isDateColumn(col);
  return [
    {
      label: 'Normal',
      weight: 80,
      rule: isDate ? { type: 'RANGE', startDate: 'TODAY-90d', endDate: 'TODAY' } : { type: 'RANGE', min: 10, max: 500 },
    },
    {
      label: 'Outlier',
      weight: 20,
      rule: isDate
        ? { type: 'RANGE', startDate: 'TODAY-2y', endDate: 'TODAY-91d' }
        : { type: 'RANGE', min: 5000, max: 50000 },
    },
  ];
}

function buildSubRuleForType(
  nextType: string | null,
  col: ColumnDef,
  otherCols: string[],
  defaultMask: string
): ColumnRuleConfig | undefined {
  if (!nextType || nextType === 'NULL') return undefined;
  if (nextType === 'CONSTANT') return { type: 'CONSTANT', constantValue: '' };
  if (nextType === 'PATTERN') return { type: 'PATTERN', mask: defaultMask };
  if (nextType === 'FAKER') return { type: 'FAKER', provider: 'internet.emailAddress' };
  if (nextType === 'RANGE') return defaultRangeRule(col);
  if (nextType === 'RELATIVE_DATE') {
    return { type: 'RELATIVE_DATE', afterColumn: otherCols[0], minDays: 1, maxDays: 30 };
  }
  return { type: 'AUTO' };
}

function SubRuleFields({
  col,
  otherCols,
  rule,
  onUpdate,
  constantPlaceholder,
  minDayLabel,
  maxDayLabel,
}: {
  col: ColumnDef;
  otherCols: string[];
  rule: ColumnRuleConfig | undefined;
  onUpdate: (next: ColumnRuleConfig) => void;
  constantPlaceholder: string;
  minDayLabel: string;
  maxDayLabel: string;
}) {
  if (!rule) return null;
  if (rule.type === 'CONSTANT') {
    return (
      <TextInput
        size="xs"
        placeholder={constantPlaceholder}
        ff="monospace"
        value={String(rule.constantValue ?? '')}
        onChange={(e) => onUpdate({ ...rule, constantValue: e.currentTarget.value })}
      />
    );
  }
  if (rule.type === 'PATTERN') {
    return (
      <TextInput
        size="xs"
        placeholder="CUST-#####"
        ff="monospace"
        value={rule.mask ?? ''}
        onChange={(e) => onUpdate({ ...rule, mask: e.currentTarget.value })}
      />
    );
  }
  if (rule.type === 'FAKER') {
    return (
      <Select
        size="xs"
        searchable
        data={buildFakerSelectData(rule.provider)}
        value={rule.provider ?? 'internet.emailAddress'}
        onChange={(val) => onUpdate({ ...rule, provider: val ?? 'internet.emailAddress' })}
      />
    );
  }
  if (rule.type === 'RANGE') {
    return isDateColumn(col) ? (
      <SimpleGrid cols={2}>
        <TextInput
          size="xs"
          label="Start"
          ff="monospace"
          value={rule.startDate ?? 'TODAY-30d'}
          onChange={(e) => onUpdate({ ...rule, startDate: e.currentTarget.value })}
        />
        <TextInput
          size="xs"
          label="End"
          ff="monospace"
          value={rule.endDate ?? 'TODAY'}
          onChange={(e) => onUpdate({ ...rule, endDate: e.currentTarget.value })}
        />
      </SimpleGrid>
    ) : (
      <SimpleGrid cols={2}>
        <NumberInput
          size="xs"
          label="Min"
          value={rule.min ?? 0}
          onChange={(val) => onUpdate({ ...rule, min: Number(val) })}
        />
        <NumberInput
          size="xs"
          label="Max"
          value={rule.max ?? 100}
          onChange={(val) => onUpdate({ ...rule, max: Number(val) })}
        />
      </SimpleGrid>
    );
  }
  if (rule.type === 'RELATIVE_DATE') {
    return (
      <Group grow>
        <Select
          size="xs"
          label="After"
          data={otherCols}
          value={rule.afterColumn ?? null}
          onChange={(val) => onUpdate({ ...rule, afterColumn: val ?? undefined })}
        />
        <NumberInput
          size="xs"
          label={minDayLabel}
          value={rule.minDays ?? 1}
          onChange={(val) => onUpdate({ ...rule, minDays: Number(val) || 0 })}
        />
        <NumberInput
          size="xs"
          label={maxDayLabel}
          value={rule.maxDays ?? 30}
          onChange={(val) => onUpdate({ ...rule, maxDays: Number(val) || 1 })}
        />
      </Group>
    );
  }
  return null;
}

export function ConditionalBranchControls({
  col,
  rule,
  table,
  onPatch,
}: {
  col: ColumnDef;
  rule: ColumnRuleConfig;
  table: TableDef;
  onPatch: (patch: Partial<ColumnRuleConfig>) => void;
}) {
  const branchRowIds = useStableRowIds(rule.cases && rule.cases.length > 0 ? rule.cases.length : 1, 'branch');
  const otherCols = table.columns.filter((c) => c.name !== col.name && !c.systemManaged).map((c) => c.name);
  const elseMode = rule.elseRule ? (rule.elseRule.type ?? 'CONSTANT') : 'NULL';
  const branches: ConditionalBranchConfig[] =
    rule.cases && rule.cases.length > 0 ? rule.cases : [{ when: rule.when ?? '', thenRule: rule.thenRule }];
  const saveBranches = (nextBranches: ConditionalBranchConfig[]) =>
    onPatch({ cases: nextBranches, when: undefined, thenRule: undefined });

  const renderSubRule = (
    label: string,
    color: string,
    branchRule: ColumnRuleConfig | undefined,
    onUpdateBranch: (next: ColumnRuleConfig | undefined) => void
  ) => (
    <Stack gap={6} p="xs" style={{ border: '1px solid var(--sdg-border)', borderRadius: 8 }}>
      <Group justify="space-between">
        <Badge size="xs" color={color} variant="light">
          {label}
        </Badge>
        <Select
          size="xs"
          w={190}
          data={BRANCH_SUBRULE_OPTIONS}
          value={branchRule ? (branchRule.type ?? 'CONSTANT') : 'NULL'}
          onChange={(v) => onUpdateBranch(buildSubRuleForType(v, col, otherCols, 'REF-####'))}
        />
      </Group>
      <SubRuleFields
        col={col}
        otherCols={otherCols}
        rule={branchRule}
        onUpdate={onUpdateBranch}
        constantPlaceholder={isDateColumn(col) ? 'TODAY-1d or 2026-01-01' : 'Fixed value'}
        minDayLabel="Min Days"
        maxDayLabel="Max Days"
      />
    </Stack>
  );

  return (
    <Stack gap="xs">
      {branches.map((br, bi) => (
        <Card key={branchRowIds.ids[bi]} withBorder p="xs" radius="sm">
          <Stack gap="xs">
            <Group justify="space-between">
              <Badge size="xs" color="gray" variant="filled">
                {bi === 0 ? 'IF (Branch 1)' : `ELSE IF (Branch ${bi + 1})`}
              </Badge>
              {branches.length > 1 && (
                <ActionIcon
                  className="sdg-danger-hover"
                  size="xs"
                  variant="subtle"
                  color="gray"
                  aria-label="Remove branch"
                  onClick={() => {
                    branchRowIds.removeAt(bi);
                    saveBranches(branches.filter((_, idx) => idx !== bi));
                  }}
                >
                  <Trash2 size={12} aria-hidden="true" />
                </ActionIcon>
              )}
            </Group>
            <VisualConditionBuilder
              variable="row"
              columns={otherCols}
              compareColumns={otherCols}
              value={br.when}
              onChange={(nextWhen) =>
                saveBranches(branches.map((item, idx) => (idx === bi ? { ...item, when: nextWhen } : item)))
              }
              label="Condition"
              placeholderValue="e.g. 750 or ACTIVE"
            />
            {renderSubRule('THEN generate', 'teal', br.thenRule, (nextRule) =>
              saveBranches(branches.map((item, idx) => (idx === bi ? { ...item, thenRule: nextRule } : item)))
            )}
          </Stack>
        </Card>
      ))}
      <Button
        size="xs"
        variant="light"
        color="gray"
        leftSection={<Plus size={12} aria-hidden="true" />}
        onClick={() => saveBranches([...branches, { when: '', thenRule: { type: 'RANGE', min: 0, max: 100 } }])}
      >
        Add Else If Branch
      </Button>
      {renderSubRule(
        elseMode === 'NULL' ? 'ELSE (Default — Leave NULL)' : 'ELSE (Default when no branch matches)',
        'gray',
        rule.elseRule,
        (next) => onPatch({ elseRule: next })
      )}
    </Stack>
  );
}

export function WeightedMixControls({
  col,
  rule,
  table,
  onPatch,
}: {
  col: ColumnDef;
  rule: ColumnRuleConfig;
  table: TableDef;
  onPatch: (patch: Partial<ColumnRuleConfig>) => void;
}) {
  const variantRowIds = useStableRowIds(
    rule.variants && rule.variants.length > 0 ? rule.variants.length : 2,
    'variant'
  );
  const otherCols = table.columns.filter((c) => c.name !== col.name && !c.systemManaged).map((c) => c.name);
  const variants: WeightedVariantConfig[] =
    rule.variants && rule.variants.length > 0 ? rule.variants : defaultWeightedMixVariants(col);
  const totalWeight = variants.reduce((acc, v) => acc + Math.max(1, v.weight ?? 1), 0) || 1;
  const saveVariants = (next: WeightedVariantConfig[]) => onPatch({ variants: next });

  return (
    <Stack gap="xs">
      <Text size="xs" c="dimmed">
        Combine 2+ generators on the same column by percentage weight (e.g., 80% normal retail amounts + 20% wholesale
        outliers).
      </Text>
      {variants.map((v, vi) => {
        const pct = Math.round((Math.max(1, v.weight ?? 1) / totalWeight) * 100);
        const updateSub = (nextRule: ColumnRuleConfig) =>
          saveVariants(variants.map((item, idx) => (idx === vi ? { ...item, rule: nextRule } : item)));
        return (
          <Card key={variantRowIds.ids[vi]} withBorder p="xs" radius="sm">
            <Stack gap="xs">
              <Group justify="space-between" wrap="nowrap">
                <Group gap="xs" wrap="nowrap" style={{ flex: 1 }}>
                  <Badge size="xs" color="gray" variant="filled">
                    {pct}%
                  </Badge>
                  <TextInput
                    size="xs"
                    placeholder={`Mix ${vi + 1}`}
                    value={v.label ?? ''}
                    onChange={(e) =>
                      saveVariants(
                        variants.map((item, idx) => (idx === vi ? { ...item, label: e.currentTarget.value } : item))
                      )
                    }
                    style={{ flex: 1 }}
                  />
                  <NumberInput
                    size="xs"
                    w={76}
                    min={1}
                    value={v.weight ?? 1}
                    onChange={(val) =>
                      saveVariants(
                        variants.map((item, idx) =>
                          idx === vi ? { ...item, weight: Math.max(1, Number(val) || 1) } : item
                        )
                      )
                    }
                  />
                </Group>
                {variants.length > 1 && (
                  <ActionIcon
                    className="sdg-danger-hover"
                    size="xs"
                    variant="subtle"
                    color="gray"
                    aria-label="Remove variant"
                    onClick={() => {
                      variantRowIds.removeAt(vi);
                      saveVariants(variants.filter((_, idx) => idx !== vi));
                    }}
                  >
                    <Trash2 size={12} aria-hidden="true" />
                  </ActionIcon>
                )}
              </Group>
              <Select
                size="xs"
                label="Generator for this slice"
                data={MIX_SUBRULE_OPTIONS}
                value={v.rule?.type ?? 'RANGE'}
                onChange={(nextType) =>
                  updateSub(buildSubRuleForType(nextType, col, otherCols, 'ACC-####') ?? { type: 'AUTO' })
                }
              />
              <SubRuleFields
                col={col}
                otherCols={otherCols}
                rule={v.rule}
                onUpdate={updateSub}
                constantPlaceholder="Fixed value"
                minDayLabel="Min d"
                maxDayLabel="Max d"
              />
            </Stack>
          </Card>
        );
      })}
      <Button
        size="xs"
        variant="light"
        color="gray"
        leftSection={<Plus size={12} aria-hidden="true" />}
        onClick={() =>
          saveVariants([
            ...variants,
            { label: `Slice ${variants.length + 1}`, weight: 10, rule: { type: 'RANGE', min: 0, max: 100 } },
          ])
        }
      >
        Add Weighted Slice
      </Button>
    </Stack>
  );
}

export function ComputedFormulaControls({
  col,
  rule,
  table,
  onPatch,
}: {
  col: ColumnDef;
  rule: ColumnRuleConfig;
  table: TableDef;
  onPatch: (patch: Partial<ColumnRuleConfig>) => void;
}) {
  return (
    <Stack gap="xs">
      <TextInput
        label="SpEL Formula Expression"
        description="Click any column preset below to insert it into the formula"
        placeholder="#row['quantity'] * #row['unit_price']"
        ff="monospace"
        value={rule.expression ?? ''}
        onChange={(e) => onPatch({ expression: e.currentTarget.value })}
      />
      <Group gap={5} wrap="wrap">
        {table.columns
          .filter((c) => c.name !== col.name)
          .map((c) => (
            <Button
              key={c.name}
              size="compact-xs"
              mih={24}
              variant="light"
              color="orange"
              onClick={() =>
                onPatch({ expression: `${rule.expression ? `${rule.expression} ` : ''}#row['${c.name}']` })
              }
            >
              + {c.name}
            </Button>
          ))}
      </Group>
    </Stack>
  );
}
