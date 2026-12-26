import {
  ActionIcon,
  Alert,
  Badge,
  Button,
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
import type { ColumnDef, ColumnRuleConfig, TableDef, WeightedValue } from '../../types';
import { useStableRowIds } from '../../utils/listKeys';
import { RuleExamplePopover } from '../RuleExamplePopover';
import { NumericCurveEditor, SeasonalDateEditor } from '../StatisticalRangeEditor';
import {
  ComputedFormulaControls,
  ConditionalBranchControls,
  defaultTieredBrackets,
  defaultWeightedMixVariants,
  isDateColumn,
  TieredBracketControls,
  WeightedMixControls,
} from './ColumnBranchControls';
import { DateBoundInput } from './DateBoundInput';
import {
  buildFakerSelectData,
  CHARSET_OPTIONS,
  CONSTANT_DATE_PRESETS,
  END_DATE_PRESETS,
  LAG_CURVE_OPTIONS,
  PATTERN_PRESETS,
  previewDynamicDate,
  START_DATE_PRESETS,
} from './datePreview';

export { defaultTieredBrackets, defaultWeightedMixVariants };

export interface ColumnGeneratorControlsProps {
  col: ColumnDef;
  rule: ColumnRuleConfig;
  table: TableDef;
  onPatch: (patch: Partial<ColumnRuleConfig>) => void;
}

export function ColumnGeneratorControls({ col, rule, table, onPatch }: ColumnGeneratorControlsProps) {
  const type = rule.type ?? 'AUTO';
  const codeSetRowIds = useStableRowIds(rule.values?.length ?? 2, 'code');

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
          <Group gap={6} wrap="wrap">
            {PATTERN_PRESETS.map((preset) => (
              <Button
                key={preset}
                size="compact-xs"
                mih={24}
                variant={rule.mask === preset ? 'filled' : 'outline'}
                color="indigo"
                onClick={() => onPatch({ mask: preset })}
              >
                {preset}
              </Button>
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
              leftSection={<Plus size={12} aria-hidden="true" />}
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
                  aria-label="Remove code"
                  disabled={values.length <= 1}
                  onClick={() => {
                    codeSetRowIds.removeAt(idx);
                    setValues(values.filter((_, i) => i !== idx));
                  }}
                >
                  <Trash2 size={13} aria-hidden="true" />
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
    case 'CONDITIONAL':
      return <ConditionalBranchControls col={col} rule={rule} table={table} onPatch={onPatch} />;
    case 'WEIGHTED_MIX':
      return <WeightedMixControls col={col} rule={rule} table={table} onPatch={onPatch} />;
    case 'COMPUTED':
      return <ComputedFormulaControls col={col} rule={rule} table={table} onPatch={onPatch} />;
    case 'TIERED_BRACKET':
      return <TieredBracketControls col={col} rule={rule} table={table} onPatch={onPatch} />;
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
                <Button
                  key={expr}
                  size="compact-xs"
                  mih={24}
                  variant={String(rule.constantValue ?? '') === expr ? 'filled' : 'light'}
                  color="indigo"
                  onClick={() => onPatch({ constantValue: expr })}
                >
                  {expr}
                </Button>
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
