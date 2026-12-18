import { useState } from 'react';
import {
  ActionIcon,
  Button,
  Collapse,
  Group,
  NumberInput,
  Paper,
  Select,
  SimpleGrid,
  Slider,
  Stack,
  Switch,
  Text,
  TextInput,
} from '@mantine/core';
import { ChevronDown, ChevronRight, Plus, Trash2 } from 'lucide-react';
import type {
  AnomalyWindowConfig,
  ColumnDef,
  ColumnRuleConfig,
  QuantilePoint,
  SeasonalPatternConfig,
  SeasonalPreset,
} from '../types';
import { CurvePreviewChart } from './CurvePreviewChart';

const DAY_LABELS = ['Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat', 'Sun'];
const MONTH_LABELS = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];

const SEASONAL_PRESET_OPTIONS: { value: SeasonalPreset; label: string }[] = [
  { value: 'BUSINESS_HOURS', label: 'Business Hours (Mon–Fri, 9–5)' },
  { value: 'MONTH_END_SURGE', label: 'Month-End Surge (Payroll / Billing)' },
  { value: 'Q4_RETAIL', label: 'Q4 Retail Holiday Spike' },
  { value: 'WEEKEND_HEAVY', label: 'Weekend Heavy (Consumer / Travel)' },
  { value: 'GROWTH_TREND', label: 'Steady Growth (+35% YoY)' },
  { value: 'CUSTOM', label: 'Custom Weights' },
];

interface NumericCurveEditorProps {
  col: ColumnDef;
  rule: ColumnRuleConfig;
  onPatch: (patch: Partial<ColumnRuleConfig>) => void;
}

/**
 * Plain-English numeric curve designer embedded inside the Column Rule Editor Drawer.
 * Hides math jargon behind intuitive Median / P10–P90 / Zero-Rate inputs and a live SVG preview,
 * while exposing Mean/StdDev and Empirical percentile breakpoints on demand.
 */
export function NumericCurveEditor({ col, rule, onPatch }: NumericCurveEditorProps) {
  const [showAdvanced, setShowAdvanced] = useState(
    Boolean(rule.mean != null || rule.stdDev != null)
  );
  const dist = rule.distribution ?? 'UNIFORM';
  const minVal = rule.min ?? 0;
  const maxVal = rule.max ?? 1000;
  const isInt = col.logicalType === 'INTEGER' || col.logicalType === 'BIGINT';
  const quantiles = rule.quantiles ?? [];

  function applyEmpiricalPreset(kind: 'bimodal' | 'skewed') {
    const lo = minVal;
    const span = Math.max(10, maxVal - minVal);
    const pts: QuantilePoint[] =
      kind === 'bimodal'
        ? [
            { p: 0.0, value: round(lo) },
            { p: 0.1, value: round(lo + span * 0.12) },
            { p: 0.3, value: round(lo + span * 0.18) },
            { p: 0.45, value: round(lo + span * 0.25) },
            { p: 0.55, value: round(lo + span * 0.72) },
            { p: 0.75, value: round(lo + span * 0.80) },
            { p: 0.9, value: round(lo + span * 0.88) },
            { p: 1.0, value: round(lo + span) },
          ]
        : [
            { p: 0.0, value: round(lo) },
            { p: 0.25, value: round(lo + span * 0.08) },
            { p: 0.5, value: round(lo + span * 0.18) },
            { p: 0.75, value: round(lo + span * 0.35) },
            { p: 0.9, value: round(lo + span * 0.62) },
            { p: 0.98, value: round(lo + span * 0.88) },
            { p: 1.0, value: round(lo + span) },
          ];
    onPatch({ distribution: 'EMPIRICAL', quantiles: pts });
  }

  function updateQuantile(idx: number, patch: Partial<QuantilePoint>) {
    const next = quantiles.map((q, i) => (i === idx ? { ...q, ...patch } : q));
    onPatch({ quantiles: next });
  }

  return (
    <Stack gap="sm">
      <SimpleGrid cols={isInt ? 2 : 3}>
        <NumberInput
          size="xs"
          label="Min"
          value={minVal}
          onChange={(v) => onPatch({ min: v === '' ? 0 : Number(v) })}
        />
        <NumberInput
          size="xs"
          label="Max"
          value={maxVal}
          onChange={(v) => onPatch({ max: v === '' ? 1000 : Number(v) })}
        />
        {!isInt && (
          <NumberInput
            size="xs"
            label="Decimals"
            min={0}
            max={6}
            value={rule.scale ?? col.scale ?? 2}
            onChange={(v) => onPatch({ scale: v === '' ? 2 : Number(v) })}
          />
        )}
      </SimpleGrid>

      <Select
        size="xs"
        label="Value Shape (Curve)"
        description="Choose how values cluster between Min and Max"
        data={[
          { value: 'UNIFORM', label: 'Flat (Uniform) — every value equally likely' },
          { value: 'NORMAL', label: 'Bell Curve (Normal) — clustered around typical value' },
          { value: 'LOG_NORMAL', label: 'Skewed Money / Tail (Log-Normal) — near median + high tail' },
          { value: 'EMPIRICAL', label: 'Real-World Curve (Empirical) — exact percentiles / two peaks' },
        ]}
        value={dist}
        onChange={(v) => {
          const next = (v as ColumnRuleConfig['distribution']) ?? 'UNIFORM';
          if (next === 'EMPIRICAL' && quantiles.length < 2) {
            applyEmpiricalPreset('skewed');
          } else {
            onPatch({ distribution: next });
          }
        }}
      />

      {(dist === 'NORMAL' || dist === 'LOG_NORMAL') && (
        <Stack gap="xs">
          <SimpleGrid cols={3}>
            <NumberInput
              size="xs"
              label="Typical (Median)"
              placeholder={dist === 'NORMAL' ? 'Midpoint' : 'Auto'}
              value={rule.median ?? ''}
              onChange={(v) => onPatch({ median: v === '' ? undefined : Number(v) })}
            />
            <NumberInput
              size="xs"
              label="Low 10% (P10)"
              placeholder="Optional"
              value={rule.p10 ?? ''}
              onChange={(v) => onPatch({ p10: v === '' ? undefined : Number(v) })}
            />
            <NumberInput
              size="xs"
              label="High 90% (P90)"
              placeholder="Optional"
              value={rule.p90 ?? ''}
              onChange={(v) => onPatch({ p90: v === '' ? undefined : Number(v) })}
            />
          </SimpleGrid>

          <Button
            size="compact-xs"
            variant="subtle"
            color="gray"
            w="fit-content"
            leftSection={showAdvanced ? <ChevronDown size={12} /> : <ChevronRight size={12} />}
            onClick={() => setShowAdvanced((o) => !o)}
          >
            Advanced: Mean &amp; Std Dev
          </Button>
          <Collapse in={showAdvanced}>
            <SimpleGrid cols={2}>
              <NumberInput
                size="xs"
                label="Mean (optional)"
                placeholder="Midpoint"
                value={rule.mean ?? ''}
                onChange={(v) => onPatch({ mean: v === '' ? undefined : Number(v) })}
              />
              <NumberInput
                size="xs"
                label="Std Dev (optional)"
                placeholder="Auto"
                value={rule.stdDev ?? ''}
                onChange={(v) => onPatch({ stdDev: v === '' ? undefined : Number(v) })}
              />
            </SimpleGrid>
          </Collapse>
        </Stack>
      )}

      {dist === 'EMPIRICAL' && (
        <Paper withBorder p="xs" radius="sm">
          <Stack gap="xs">
            <Group justify="space-between" gap="xs">
              <Text size="xs" fw={600}>
                Percentile Breakpoints
              </Text>
              <Group gap={4}>
                <Button size="compact-xs" variant="light" onClick={() => applyEmpiricalPreset('bimodal')}>
                  Two-Peak Example
                </Button>
                <Button size="compact-xs" variant="light" onClick={() => applyEmpiricalPreset('skewed')}>
                  Skewed Example
                </Button>
              </Group>
            </Group>
            {quantiles.map((q, idx) => (
              <Group key={idx} gap="xs" wrap="nowrap">
                <NumberInput
                  size="xs"
                  label={idx === 0 ? 'Percentile (%)' : undefined}
                  min={0}
                  max={100}
                  step={5}
                  suffix="%"
                  w={110}
                  value={Math.round(q.p * 100)}
                  onChange={(v) => updateQuantile(idx, { p: Math.min(1, Math.max(0, Number(v) / 100)) })}
                />
                <NumberInput
                  size="xs"
                  label={idx === 0 ? 'Value' : undefined}
                  style={{ flex: 1 }}
                  value={q.value}
                  onChange={(v) => updateQuantile(idx, { value: Number(v) || 0 })}
                />
                <ActionIcon
                  size="sm"
                  variant="subtle"
                  color="red"
                  mt={idx === 0 ? 18 : 0}
                  aria-label={`Remove percentile row ${idx + 1}`}
                  disabled={quantiles.length <= 2}
                  onClick={() => onPatch({ quantiles: quantiles.filter((_, i) => i !== idx) })}
                >
                  <Trash2 size={13} />
                </ActionIcon>
              </Group>
            ))}
            <Button
              size="compact-xs"
              variant="subtle"
              w="fit-content"
              leftSection={<Plus size={12} />}
              onClick={() =>
                onPatch({
                  quantiles: [
                    ...quantiles,
                    { p: 0.5, value: round((minVal + maxVal) / 2) },
                  ],
                })
              }
            >
              Add Breakpoint
            </Button>
          </Stack>
        </Paper>
      )}

      {minVal <= 0 && maxVal >= 0 && (
        <Stack gap={2}>
          <Group justify="space-between">
            <Text size="xs" c="dimmed">
              Exact-Zero Chance (e.g., 70% of discounts are 0)
            </Text>
            <Text size="xs" fw={600}>
              {Math.round((rule.zeroRate ?? 0) * 100)}%
            </Text>
          </Group>
          <Slider
            size="xs"
            min={0}
            max={95}
            step={5}
            value={Math.round((rule.zeroRate ?? 0) * 100)}
            onChange={(v) => onPatch({ zeroRate: v === 0 ? undefined : v / 100 })}
          />
        </Stack>
      )}

      <CurvePreviewChart rule={rule} min={minVal} max={maxVal} logicalType={col.logicalType} />
    </Stack>
  );
}

interface SeasonalDateEditorProps {
  col: ColumnDef;
  rule: ColumnRuleConfig;
  onPatch: (patch: Partial<ColumnRuleConfig>) => void;
}

/**
 * Date/timestamp distribution selector with seasonal presets, custom day-of-week & month weights,
 * annual growth trend, anomaly burst windows, and live preview chart.
 */
export function SeasonalDateEditor({ col, rule, onPatch }: SeasonalDateEditorProps) {
  const [showWeights, setShowWeights] = useState(false);
  const dist = rule.distribution ?? 'UNIFORM';
  const sp: SeasonalPatternConfig = rule.seasonalPattern ?? { preset: 'BUSINESS_HOURS' };
  const dow = sp.dayOfWeekWeights ?? [1, 1, 1, 1, 1, 1, 1];
  const months = sp.monthOfYearWeights ?? [1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1];
  const windows = sp.anomalyWindows ?? [];

  function patchSeasonal(partial: Partial<SeasonalPatternConfig>) {
    onPatch({
      distribution: 'SEASONAL',
      seasonalPattern: { ...sp, ...partial },
    });
  }

  function updateWindow(idx: number, partial: Partial<AnomalyWindowConfig>) {
    patchSeasonal({
      anomalyWindows: windows.map((w, i) => (i === idx ? { ...w, ...partial } : w)),
    });
  }

  return (
    <Stack gap="xs">
      <Group justify="space-between" wrap="wrap" gap="sm">
        <Select
          size="xs"
          label="Date Distribution"
          w={230}
          data={[
            { value: 'UNIFORM', label: 'Flat across range' },
            { value: 'RECENT_WEIGHTED', label: 'Recent-weighted (more near end)' },
            { value: 'SEASONAL', label: 'Seasonal Pattern / Trend / Spikes' },
          ]}
          value={dist}
          onChange={(v) => {
            const next = (v as ColumnRuleConfig['distribution']) ?? 'UNIFORM';
            onPatch({
              distribution: next,
              seasonalPattern: next === 'SEASONAL' ? sp : rule.seasonalPattern,
            });
          }}
        />
        <Switch
          size="xs"
          mt="md"
          label="Business days only (Mon–Fri)"
          checked={Boolean(rule.businessDaysOnly)}
          onChange={(e) => onPatch({ businessDaysOnly: e.currentTarget.checked })}
        />
      </Group>

      {dist === 'SEASONAL' && (
        <Paper withBorder p="xs" radius="sm">
          <Stack gap="xs">
            <Select
              size="xs"
              label="Seasonal Preset"
              data={SEASONAL_PRESET_OPTIONS}
              value={sp.preset ?? 'BUSINESS_HOURS'}
              onChange={(v) =>
                patchSeasonal({
                  preset: (v as SeasonalPreset) ?? 'BUSINESS_HOURS',
                  dayOfWeekWeights: undefined,
                  monthOfYearWeights: undefined,
                  hourOfDayWeights: undefined,
                  trendPerYear: undefined,
                  monthEndBoost: undefined,
                })
              }
            />

            <SimpleGrid cols={2}>
              <NumberInput
                size="xs"
                label="Yearly Trend (%)"
                placeholder="e.g. 25"
                min={-90}
                max={500}
                suffix="%"
                value={sp.trendPerYear != null ? Math.round(sp.trendPerYear * 100) : ''}
                onChange={(v) => patchSeasonal({ trendPerYear: v === '' ? undefined : Number(v) / 100 })}
              />
              <NumberInput
                size="xs"
                label="Month-End Boost (×)"
                placeholder="e.g. 2.5"
                min={0}
                max={20}
                step={0.5}
                value={sp.monthEndBoost ?? ''}
                onChange={(v) => patchSeasonal({ monthEndBoost: v === '' ? undefined : Number(v) })}
              />
            </SimpleGrid>

            <Button
              size="compact-xs"
              variant="subtle"
              color="gray"
              w="fit-content"
              leftSection={showWeights ? <ChevronDown size={12} /> : <ChevronRight size={12} />}
              onClick={() => setShowWeights((o) => !o)}
            >
              Custom Weekday &amp; Month Weights
            </Button>
            <Collapse in={showWeights}>
              <Stack gap="xs">
                <Text size="11px" fw={600} c="dimmed">
                  Day-of-Week Relative Weights (0 = skip day)
                </Text>
                <SimpleGrid cols={7} spacing={4}>
                  {DAY_LABELS.map((lbl, i) => (
                    <NumberInput
                      key={lbl}
                      size="xs"
                      label={lbl}
                      min={0}
                      max={10}
                      step={0.25}
                      hideControls
                      value={dow[i]}
                      onChange={(v) => {
                        const next = [...dow];
                        next[i] = Math.max(0, Number(v) || 0);
                        patchSeasonal({ dayOfWeekWeights: next });
                      }}
                    />
                  ))}
                </SimpleGrid>
                <Text size="11px" fw={600} c="dimmed">
                  Month-of-Year Relative Weights
                </Text>
                <SimpleGrid cols={6} spacing={4}>
                  {MONTH_LABELS.map((lbl, i) => (
                    <NumberInput
                      key={lbl}
                      size="xs"
                      label={lbl}
                      min={0}
                      max={10}
                      step={0.25}
                      hideControls
                      value={months[i]}
                      onChange={(v) => {
                        const next = [...months];
                        next[i] = Math.max(0, Number(v) || 0);
                        patchSeasonal({ monthOfYearWeights: next });
                      }}
                    />
                  ))}
                </SimpleGrid>
              </Stack>
            </Collapse>

            <Stack gap={4}>
              <Group justify="space-between">
                <Text size="11px" fw={600} c="dimmed">
                  Spike / Anomaly Windows (optional)
                </Text>
                <Button
                  size="compact-xs"
                  variant="subtle"
                  leftSection={<Plus size={11} />}
                  onClick={() =>
                    patchSeasonal({
                      anomalyWindows: [
                        ...windows,
                        { label: 'Holiday Surge', startDate: '2025-11-24', endDate: '2025-11-30', multiplier: 5 },
                      ],
                    })
                  }
                >
                  Add Window
                </Button>
              </Group>
              {windows.map((w, idx) => (
                <Group key={idx} gap={4} wrap="nowrap">
                  <TextInput
                    size="xs"
                    placeholder="Label"
                    w={95}
                    value={w.label ?? ''}
                    onChange={(e) => updateWindow(idx, { label: e.currentTarget.value })}
                  />
                  <TextInput
                    size="xs"
                    placeholder="YYYY-MM-DD"
                    ff="monospace"
                    style={{ flex: 1 }}
                    value={w.startDate}
                    onChange={(e) => updateWindow(idx, { startDate: e.currentTarget.value })}
                  />
                  <TextInput
                    size="xs"
                    placeholder="YYYY-MM-DD"
                    ff="monospace"
                    style={{ flex: 1 }}
                    value={w.endDate}
                    onChange={(e) => updateWindow(idx, { endDate: e.currentTarget.value })}
                  />
                  <NumberInput
                    size="xs"
                    min={0}
                    max={50}
                    w={62}
                    suffix="×"
                    hideControls
                    value={w.multiplier ?? 3}
                    onChange={(v) => updateWindow(idx, { multiplier: Math.max(0, Number(v) || 0) })}
                  />
                  <ActionIcon
                    size="sm"
                    variant="subtle"
                    color="red"
                    aria-label={`Remove anomaly window ${idx + 1}`}
                    onClick={() => patchSeasonal({ anomalyWindows: windows.filter((_, i) => i !== idx) })}
                  >
                    <Trash2 size={12} />
                  </ActionIcon>
                </Group>
              ))}
            </Stack>
          </Stack>
        </Paper>
      )}

      <CurvePreviewChart rule={rule} logicalType={col.logicalType} />
    </Stack>
  );
}

function round(v: number): number {
  return Math.round(v * 100) / 100;
}
