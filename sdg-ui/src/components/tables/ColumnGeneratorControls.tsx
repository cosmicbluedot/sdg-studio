import {
  ActionIcon,
  Alert,
  Badge,
  Button,
  Card,
  Group,
  NumberInput,
  Select,
  SimpleGrid,
  Stack,
  Switch,
  Text,
  TextInput,
} from '@mantine/core';
import { Plus, Trash2 } from 'lucide-react';
import type {
  ColumnDef,
  ColumnRuleConfig,
  ConditionalBranchConfig,
  TableDef,
  WeightedValue,
  WeightedVariantConfig,
} from '../../types';
import { useStableRowIds } from '../../utils/listKeys';
import { RuleExamplePopover } from '../RuleExamplePopover';
import { NumericCurveEditor, SeasonalDateEditor } from '../StatisticalRangeEditor';
import { VisualConditionBuilder } from '../VisualConditionBuilder';
import {
  BRANCH_SUBRULE_OPTIONS,
  buildFakerSelectData,
  CHARSET_OPTIONS,
  CONSTANT_DATE_PRESETS,
  END_DATE_PRESETS,
  LAG_CURVE_OPTIONS,
  MIX_SUBRULE_OPTIONS,
  PATTERN_PRESETS,
  previewDynamicDate,
  START_DATE_PRESETS,
} from './datePreview';

function isDateColumn(col: ColumnDef): boolean {
  return col.logicalType === 'DATE' || col.logicalType === 'TIMESTAMP';
}

function defaultRangeRule(col: ColumnDef): ColumnRuleConfig {
  return isDateColumn(col)
    ? { type: 'RANGE', startDate: 'TODAY-30d', endDate: 'TODAY' }
    : { type: 'RANGE', min: 0, max: 100 };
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

function DateBoundInput({
  label,
  placeholder,
  value,
  rawValue,
  presets,
  onChange,
}: {
  label: string;
  placeholder: string;
  value: string;
  rawValue: string | undefined;
  presets: { label: string; value: string }[];
  onChange: (next: string) => void;
}) {
  const prev = previewDynamicDate(value, true);
  return (
    <Stack gap={4}>
      <TextInput
        label={label}
        placeholder={placeholder}
        ff="monospace"
        value={value}
        error={prev && !prev.valid ? prev.text : undefined}
        description={prev?.valid ? `Resolves to → ${prev.text}` : undefined}
        onChange={(e) => onChange(e.currentTarget.value)}
      />
      <Group gap={4} wrap="wrap">
        {presets.map((p) => (
          <Badge
            key={p.value}
            size="xs"
            variant={rawValue === p.value ? 'filled' : 'light'}
            color={rawValue === p.value ? 'indigo' : 'gray'}
            style={{ cursor: 'pointer' }}
            onClick={() => onChange(p.value)}
          >
            {p.label}
          </Badge>
        ))}
      </Group>
    </Stack>
  );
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

export interface ColumnGeneratorControlsProps {
  col: ColumnDef;
  rule: ColumnRuleConfig;
  table: TableDef;
  onPatch: (patch: Partial<ColumnRuleConfig>) => void;
}

export function ColumnGeneratorControls({ col, rule, table, onPatch }: ColumnGeneratorControlsProps) {
  const type = rule.type ?? 'AUTO';
  const codeSetRowIds = useStableRowIds(rule.values?.length ?? 2, 'code');
  const branchRowIds = useStableRowIds(rule.cases && rule.cases.length > 0 ? rule.cases.length : 1, 'branch');
  const variantRowIds = useStableRowIds(
    rule.variants && rule.variants.length > 0 ? rule.variants.length : 2,
    'variant'
  );
  switch (type) {
    case 'PATTERN':
      return (
        <Stack gap="xs">
          <TextInput
            label="Pattern Mask"
            description="Use # for digit (0-9), ? for uppercase letter (A-Z), @ for lowercase, * for alphanumeric"
            placeholder="CUST-#####"
            ff="monospace"
            value={rule.mask ?? ''}
            onChange={(e) => onPatch({ mask: e.currentTarget.value })}
          />
          <Group gap={6}>
            {PATTERN_PRESETS.map((preset) => (
              <Badge
                key={preset}
                size="sm"
                variant="outline"
                color="indigo"
                style={{ cursor: 'pointer' }}
                onClick={() => onPatch({ mask: preset })}
              >
                {preset}
              </Badge>
            ))}
          </Group>
        </Stack>
      );
    case 'REGEX':
      return (
        <TextInput
          label="Regular Expression"
          placeholder="[A-Z]{3}-[0-9]{6}"
          ff="monospace"
          value={rule.regex ?? ''}
          onChange={(e) => onPatch({ regex: e.currentTarget.value })}
        />
      );
    case 'SEQUENCE':
      return (
        <Stack gap="xs">
          <SimpleGrid cols={2}>
            <NumberInput label="Start" value={rule.start ?? 1} onChange={(v) => onPatch({ start: Number(v) || 1 })} />
            <NumberInput label="Step" value={rule.step ?? 1} onChange={(v) => onPatch({ step: Number(v) || 1 })} />
          </SimpleGrid>
          <TextInput
            label="String Format (Java printf)"
            placeholder="%09d"
            ff="monospace"
            value={rule.format ?? ''}
            onChange={(e) => onPatch({ format: e.currentTarget.value })}
          />
        </Stack>
      );
    case 'STRING':
      return (
        <Stack gap="xs">
          <SimpleGrid cols={2}>
            <NumberInput
              label="Min Length"
              min={1}
              value={rule.minLength ?? 4}
              onChange={(v) => onPatch({ minLength: Number(v) || 1 })}
            />
            <NumberInput
              label="Max Length"
              min={1}
              value={rule.maxLength ?? col.length ?? 16}
              onChange={(v) => onPatch({ maxLength: Number(v) || 16 })}
            />
          </SimpleGrid>
          <Select
            label="Character Set"
            data={CHARSET_OPTIONS}
            value={rule.charset ?? 'ALPHANUMERIC'}
            onChange={(v) => onPatch({ charset: v ?? 'ALPHANUMERIC' })}
          />
        </Stack>
      );
    case 'CODE_SET': {
      const values: WeightedValue[] = rule.values ?? [
        { value: 'ACTIVE', weight: 70 },
        { value: 'INACTIVE', weight: 30 },
      ];
      const totalWeight = values.reduce((acc, v) => acc + Math.max(1, v.weight || 1), 0);
      const setValues = (next: WeightedValue[]) => onPatch({ values: next });
      return (
        <Stack gap="xs">
          <Group justify="space-between">
            <Text size="sm" fw={500}>
              Allowed Values &amp; Weights
            </Text>
            <Button
              size="compact-xs"
              variant="light"
              leftSection={<Plus size={12} />}
              onClick={() => setValues([...values, { value: 'NEW_CODE', weight: 10 }])}
            >
              Add Code
            </Button>
          </Group>
          {values.map((wv, idx) => {
            const pct = totalWeight > 0 ? Math.round((Math.max(1, wv.weight || 1) / totalWeight) * 100) : 0;
            return (
              <Group key={codeSetRowIds.ids[idx]} gap="xs" wrap="nowrap">
                <TextInput
                  size="xs"
                  flex={1}
                  value={wv.value}
                  onChange={(e) => {
                    const next = [...values];
                    next[idx] = { ...wv, value: e.currentTarget.value };
                    setValues(next);
                  }}
                />
                <NumberInput
                  size="xs"
                  w={74}
                  min={1}
                  value={wv.weight}
                  onChange={(v) => {
                    const next = [...values];
                    next[idx] = { ...wv, weight: Number(v) || 1 };
                    setValues(next);
                  }}
                />
                <Badge size="xs" variant="light" color="gray" w={44}>
                  {pct}%
                </Badge>
                <ActionIcon
                  className="sdg-danger-hover"
                  size="sm"
                  variant="subtle"
                  color="gray"
                  disabled={values.length <= 1}
                  onClick={() => {
                    codeSetRowIds.removeAt(idx);
                    setValues(values.filter((_, i) => i !== idx));
                  }}
                >
                  <Trash2 size={13} />
                </ActionIcon>
              </Group>
            );
          })}
        </Stack>
      );
    }
    case 'RANGE':
      if (isDateColumn(col)) {
        return (
          <Stack gap="sm">
            <SimpleGrid cols={2}>
              <DateBoundInput
                label="Start Date"
                placeholder="2024-01-01, TODAY-5m, or #parent['col']"
                value={rule.startDate ?? '2022-01-01'}
                rawValue={rule.startDate}
                presets={START_DATE_PRESETS}
                onChange={(startDate) => onPatch({ startDate })}
              />
              <DateBoundInput
                label="End Date"
                placeholder="TODAY, TODAY+30d, or #fk['col']['attr']"
                value={rule.endDate ?? '2026-12-31'}
                rawValue={rule.endDate}
                presets={END_DATE_PRESETS}
                onChange={(endDate) => onPatch({ endDate })}
              />
            </SimpleGrid>
            <SeasonalDateEditor col={col} rule={rule} onPatch={onPatch} />
            <Text size="xs" c="dimmed">
              Supports fixed dates (<code>2025-01-01</code>), relative offsets (<code>TODAY-1d</code>,{' '}
              <code>TODAY-5m</code>, <code>TODAY+30d</code>, <code>NOW-24h</code>, <code>START_OF_MONTH-3m</code>), and
              parent/FK references (<code>#parent[&apos;col&apos;]</code>,{' '}
              <code>#fk[&apos;fk_col&apos;][&apos;col&apos;]</code>).
            </Text>
          </Stack>
        );
      }
      return <NumericCurveEditor col={col} rule={rule} onPatch={onPatch} />;
    case 'RELATIVE_DATE':
      return (
        <Stack gap="xs">
          <Select
            label="After Column"
            data={table.columns.filter((c) => c.name !== col.name).map((c) => c.name)}
            value={rule.afterColumn ?? null}
            onChange={(v) => onPatch({ afterColumn: v ?? undefined })}
          />
          <SimpleGrid cols={2}>
            <NumberInput
              label="Min Days After"
              value={rule.minDays ?? 1}
              onChange={(v) => onPatch({ minDays: Number(v) || 0 })}
            />
            <NumberInput
              label="Max Days After"
              value={rule.maxDays ?? 30}
              onChange={(v) => onPatch({ maxDays: Number(v) || 1 })}
            />
          </SimpleGrid>
          <Select
            size="xs"
            label={
              <Group gap={6} display="inline-flex">
                <span>Gap Curve (how lags cluster)</span>
                <RuleExamplePopover ruleId="date-lag-curve" />
              </Group>
            }
            data={LAG_CURVE_OPTIONS}
            value={rule.distribution ?? 'UNIFORM'}
            onChange={(v) =>
              onPatch({ distribution: !v || v === 'UNIFORM' ? undefined : (v as ColumnRuleConfig['distribution']) })
            }
          />
          {rule.distribution && rule.distribution !== 'UNIFORM' && (
            <SimpleGrid cols={2}>
              <NumberInput
                size="xs"
                label="Median Days (opt)"
                placeholder="Auto"
                min={rule.minDays ?? 0}
                max={rule.maxDays ?? 30}
                value={rule.median ?? ''}
                onChange={(v) => onPatch({ median: v === '' ? undefined : Number(v) })}
              />
              <NumberInput
                size="xs"
                label="P90 Days (opt)"
                placeholder="Auto"
                min={rule.minDays ?? 0}
                max={rule.maxDays ?? 30}
                value={rule.p90 ?? ''}
                onChange={(v) => onPatch({ p90: v === '' ? undefined : Number(v) })}
              />
            </SimpleGrid>
          )}
          <Switch
            size="xs"
            label="Business days only (snap weekends to Mon)"
            checked={Boolean(rule.businessDaysOnly)}
            onChange={(e) => onPatch({ businessDaysOnly: e.currentTarget.checked })}
          />
        </Stack>
      );
    case 'LEGACY_DATE': {
      const legStartPrev = previewDynamicDate(rule.startDate ?? '2020-01-01');
      const legEndPrev = previewDynamicDate(rule.endDate ?? 'TODAY');
      const isNumericCol = ['INTEGER', 'BIGINT', 'DECIMAL'].includes(col.logicalType);
      const fmt = (rule.format ?? 'yyyyMMdd').trim();
      const dropsLeadingZero = isNumericCol && /^[Md]/.test(fmt);
      return (
        <Stack gap="xs">
          <TextInput
            label="Format Pattern"
            placeholder="yyyyMMdd"
            ff="monospace"
            value={rule.format ?? 'yyyyMMdd'}
            onChange={(e) => onPatch({ format: e.currentTarget.value })}
          />
          {dropsLeadingZero && (
            <Alert variant="light" color="orange" py={6} px="xs">
              <Text size="xs">
                <strong>Leading zero note:</strong> <code>{col.name}</code> is numeric (<code>{col.rawSqlType}</code>),
                so values like <code>07252021</code> become <code>7252021</code>. Use <code>yyyyMMdd</code> for numeric
                dates, or a <code>CHAR(8)</code>/<code>VARCHAR</code> column if leading zeros must be preserved.
              </Text>
            </Alert>
          )}
          <SimpleGrid cols={2}>
            <TextInput
              label="Start Date (ISO or TODAY-5m)"
              ff="monospace"
              value={rule.startDate ?? '2020-01-01'}
              error={legStartPrev && !legStartPrev.valid ? legStartPrev.text : undefined}
              description={legStartPrev?.valid ? `→ ${legStartPrev.text}` : undefined}
              onChange={(e) => onPatch({ startDate: e.currentTarget.value })}
            />
            <TextInput
              label="End Date (ISO or TODAY)"
              ff="monospace"
              value={rule.endDate ?? 'TODAY'}
              error={legEndPrev && !legEndPrev.valid ? legEndPrev.text : undefined}
              description={legEndPrev?.valid ? `→ ${legEndPrev.text}` : undefined}
              onChange={(e) => onPatch({ endDate: e.currentTarget.value })}
            />
          </SimpleGrid>
          <Switch
            size="xs"
            label="Business days only (Mon–Fri)"
            checked={Boolean(rule.businessDaysOnly)}
            onChange={(e) => onPatch({ businessDaysOnly: e.currentTarget.checked })}
          />
        </Stack>
      );
    }
    case 'PAYLOAD':
      return (
        <Stack gap="xs">
          <Select
            label="Format"
            data={['JSON', 'XML']}
            value={rule.payloadFormat ?? 'JSON'}
            onChange={(v) => onPatch({ payloadFormat: v ?? 'JSON' })}
          />
          <TextInput
            label="Template"
            description="Supports {{enum:A,B}}, {{int:1,99}}, {{uuid}}, {{date}}, {{row.colName}}"
            ff="monospace"
            value={rule.payloadTemplate ?? '{"channel":"{{enum:WEB,APP}}","ref":"{{uuid}}"}'}
            onChange={(e) => onPatch({ payloadTemplate: e.currentTarget.value })}
          />
        </Stack>
      );
    case 'FAKER':
      return (
        <Select
          label="Datafaker Provider"
          searchable
          data={buildFakerSelectData(rule.provider)}
          value={rule.provider ?? 'name.fullName'}
          onChange={(v) => onPatch({ provider: v ?? 'name.fullName' })}
        />
      );
    case 'CONDITIONAL': {
      const otherCols = table.columns.filter((c) => c.name !== col.name && !c.systemManaged).map((c) => c.name);
      const elseMode = rule.elseRule ? (rule.elseRule.type ?? 'CONSTANT') : 'NULL';
      // Normalize legacy single (when + thenRule) seamlessly into multi-branch cases[]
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
                      <Trash2 size={12} />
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
            leftSection={<Plus size={12} />}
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
    case 'WEIGHTED_MIX': {
      const otherCols = table.columns.filter((c) => c.name !== col.name && !c.systemManaged).map((c) => c.name);
      const variants: WeightedVariantConfig[] =
        rule.variants && rule.variants.length > 0 ? rule.variants : defaultWeightedMixVariants(col);
      const totalWeight = variants.reduce((acc, v) => acc + Math.max(1, v.weight ?? 1), 0) || 1;
      const saveVariants = (next: WeightedVariantConfig[]) => onPatch({ variants: next });

      return (
        <Stack gap="xs">
          <Text size="xs" c="dimmed">
            Combine 2+ generators on the same column by percentage weight (e.g., 80% normal retail amounts + 20%
            wholesale outliers).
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
                        <Trash2 size={12} />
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
            leftSection={<Plus size={12} />}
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
    case 'COMPUTED':
      return (
        <Stack gap="xs">
          <TextInput
            label="SpEL Formula Expression"
            description="Click any column badge below to insert it into the formula"
            placeholder="#row['quantity'] * #row['unit_price']"
            ff="monospace"
            value={rule.expression ?? ''}
            onChange={(e) => onPatch({ expression: e.currentTarget.value })}
          />
          <Group gap={5} wrap="wrap">
            {table.columns
              .filter((c) => c.name !== col.name)
              .map((c) => (
                <Badge
                  key={c.name}
                  size="xs"
                  variant="light"
                  color="orange"
                  style={{ cursor: 'pointer' }}
                  onClick={() =>
                    onPatch({ expression: `${rule.expression ? rule.expression + ' ' : ''}#row['${c.name}']` })
                  }
                >
                  + {c.name}
                </Badge>
              ))}
          </Group>
        </Stack>
      );
    case 'CONSTANT': {
      const isDateCol = isDateColumn(col);
      const constPrev = isDateCol ? previewDynamicDate(String(rule.constantValue ?? ''), false) : null;
      return (
        <Stack gap={6}>
          <TextInput
            label={isDateCol ? 'Fixed Date / Dynamic Expression' : 'Fixed Value'}
            placeholder={isDateCol ? 'TODAY-1d, TODAY-5m, NOW, or 2026-01-01' : undefined}
            ff={isDateCol ? 'monospace' : undefined}
            value={String(rule.constantValue ?? '')}
            error={constPrev && !constPrev.valid ? constPrev.text : undefined}
            description={constPrev?.valid ? `Resolves to → ${constPrev.text}` : undefined}
            onChange={(e) => onPatch({ constantValue: e.currentTarget.value })}
          />
          {isDateCol && (
            <Group gap={4} wrap="wrap">
              {CONSTANT_DATE_PRESETS.map((expr) => (
                <Badge
                  key={expr}
                  size="xs"
                  variant={String(rule.constantValue ?? '') === expr ? 'filled' : 'light'}
                  color="indigo"
                  style={{ cursor: 'pointer' }}
                  onClick={() => onPatch({ constantValue: expr })}
                >
                  {expr}
                </Badge>
              ))}
            </Group>
          )}
        </Stack>
      );
    }
    default:
      return (
        <Alert color="gray" variant="light">
          SDG will automatically synthesize realistic {col.logicalType} values while respecting any database CHECK /
          ENUM constraints and column name heuristics.
        </Alert>
      );
  }
}
