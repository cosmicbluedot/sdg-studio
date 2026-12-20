import { useState } from 'react';
import {
  ActionIcon,
  Badge,
  Button,
  Checkbox,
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
  Textarea,
  TextInput,
} from '@mantine/core';
import { ChevronDown, ChevronRight, Plus, Sparkles, Trash2 } from 'lucide-react';
import { api } from '../api';
import type {
  AnomalyWindowConfig,
  ColumnDef,
  ColumnRuleConfig,
  QuantilePoint,
  SeasonalPatternConfig,
  SeasonalPreset,
  WhatIfOverlayConfig,
} from '../types';
import { CurvePreviewChart } from './CurvePreviewChart';
import { RuleExamplePopover } from './RuleExamplePopover';
import { useStableRowIds } from '../utils/listKeys';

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
  const [showAdvanced, setShowAdvanced] = useState(Boolean(rule.mean != null || rule.stdDev != null));
  const [showFit, setShowFit] = useState(false);
  const [sampleText, setSampleText] = useState('');
  const [discreteHint, setDiscreteHint] = useState(col.logicalType === 'INTEGER' || col.logicalType === 'BIGINT');
  const [fitting, setFitting] = useState(false);
  const [fitNote, setFitNote] = useState<{ ok: boolean; text: string } | null>(null);
  const [showWhatIf, setShowWhatIf] = useState(Boolean(rule.whatIf?.enabled));
  const dist = rule.distribution ?? 'UNIFORM';
  const minVal = rule.min ?? 0;
  const maxVal = rule.max ?? 1000;
  const isInt = col.logicalType === 'INTEGER' || col.logicalType === 'BIGINT';
  const quantiles = rule.quantiles ?? [];
  const quantileRowIds = useStableRowIds(quantiles.length, 'quantile');
  const whatIf: WhatIfOverlayConfig = rule.whatIf ?? { enabled: false };

  function patchWhatIf(partial: Partial<WhatIfOverlayConfig>) {
    const next: WhatIfOverlayConfig = { ...whatIf, ...partial };
    onPatch({ whatIf: next.enabled ? next : undefined });
  }

  async function handleFitSamples() {
    const nums = sampleText
      .split(/[\s,;]+/)
      .map((s) => Number(s.replace(/[$,%]/g, '')))
      .filter((n) => Number.isFinite(n));
    if (nums.length < 3) {
      setFitNote({ ok: false, text: 'Paste at least 3 numbers separated by commas, spaces, or newlines.' });
      return;
    }
    setFitting(true);
    setFitNote(null);
    try {
      const res = await api.fitSamples(nums, discreteHint);
      onPatch({
        distribution: res.suggestedRule.distribution,
        min: res.suggestedRule.min,
        max: res.suggestedRule.max,
        mean: res.suggestedRule.mean,
        median: res.suggestedRule.median,
        stdDev: res.suggestedRule.stdDev,
        p10: res.suggestedRule.p10,
        p90: res.suggestedRule.p90,
        alpha: res.suggestedRule.alpha,
        beta: res.suggestedRule.beta,
        dispersion: res.suggestedRule.dispersion,
        zeroRate: res.suggestedRule.zeroRate,
        quantiles: res.suggestedRule.quantiles,
      });
      setFitNote({
        ok: true,
        text: `Picked ${res.recommendedDistribution} (${res.fitScorePct.toFixed(1)}% match) — ${res.explanation}`,
      });
    } catch (e) {
      setFitNote({ ok: false, text: String(e) });
    } finally {
      setFitting(false);
    }
  }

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
            { p: 0.75, value: round(lo + span * 0.8) },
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
        label={
          <Group gap={6} display="inline-flex">
            <span>Value Shape (Curve)</span>
            <RuleExamplePopover ruleId="distribution-shapes" />
          </Group>
        }
        description="Choose how values cluster between Min and Max"
        data={[
          { value: 'UNIFORM', label: 'Flat (Uniform) — every value equally likely' },
          { value: 'NORMAL', label: 'Bell Curve (Normal) — clustered around typical value' },
          { value: 'LOG_NORMAL', label: 'Skewed Money / Tail (Log-Normal) — near median + high tail' },
          { value: 'BETA', label: 'Bounded / Left-Skewed (Beta) — scores, ratings, uptime %' },
          { value: 'PARETO', label: '80/20 Power Law (Pareto) — many small, a few huge' },
          { value: 'POISSON', label: 'Event Counts (Poisson) — steady discrete counts (0, 1, 2…)' },
          { value: 'NEGATIVE_BINOMIAL', label: 'Spiky Counts (Negative Binomial) — many low + bursty spikes' },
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

      {(dist === 'POISSON' || dist === 'NEGATIVE_BINOMIAL') && (
        <SimpleGrid cols={dist === 'NEGATIVE_BINOMIAL' ? 2 : 1}>
          <NumberInput
            size="xs"
            label="Average Count (Mean)"
            description="Typical discrete count per row"
            min={0.1}
            step={0.5}
            placeholder="Auto"
            value={rule.mean ?? ''}
            onChange={(v) => onPatch({ mean: v === '' ? undefined : Number(v) })}
          />
          {dist === 'NEGATIVE_BINOMIAL' && (
            <NumberInput
              size="xs"
              label="Spikiness / Dispersion (r)"
              description="Smaller r = heavier spikes (0.5–10)"
              min={0.1}
              step={0.25}
              placeholder="1.0"
              value={rule.dispersion ?? ''}
              onChange={(v) => onPatch({ dispersion: v === '' ? undefined : Number(v) })}
            />
          )}
        </SimpleGrid>
      )}

      {dist === 'BETA' && (
        <Stack gap={6}>
          <SimpleGrid cols={2}>
            <NumberInput
              size="xs"
              label="Alpha (α)"
              min={0.1}
              step={0.25}
              placeholder="5.0"
              value={rule.alpha ?? ''}
              onChange={(v) => onPatch({ alpha: v === '' ? undefined : Number(v) })}
            />
            <NumberInput
              size="xs"
              label="Beta (β)"
              min={0.1}
              step={0.25}
              placeholder="2.0"
              value={rule.beta ?? ''}
              onChange={(v) => onPatch({ beta: v === '' ? undefined : Number(v) })}
            />
          </SimpleGrid>
          <Group gap={4} wrap="wrap">
            <Text size="10px" c="dimmed">
              Presets:
            </Text>
            <Button size="compact-xs" variant="light" onClick={() => onPatch({ alpha: 5, beta: 1.5 })}>
              Left-Skewed (5 / 1.5)
            </Button>
            <Button size="compact-xs" variant="light" onClick={() => onPatch({ alpha: 1.5, beta: 5 })}>
              Right-Skewed (1.5 / 5)
            </Button>
            <Button size="compact-xs" variant="light" onClick={() => onPatch({ alpha: 0.5, beta: 0.5 })}>
              U-Shaped (0.5 / 0.5)
            </Button>
          </Group>
        </Stack>
      )}

      {dist === 'PARETO' && (
        <Group gap="xs" align="flex-end">
          <NumberInput
            size="xs"
            label="Tail Steepness (α)"
            description="Lower α = heavier tail (1.16 ≈ classic 80/20)"
            min={0.2}
            max={10}
            step={0.05}
            style={{ flex: 1 }}
            placeholder="1.16"
            value={rule.alpha ?? ''}
            onChange={(v) => onPatch({ alpha: v === '' ? undefined : Number(v) })}
          />
          <Button size="xs" variant="light" onClick={() => onPatch({ alpha: 1.16 })}>
            80/20 Preset (1.16)
          </Button>
        </Group>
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
              <Group key={quantileRowIds.ids[idx]} gap="xs" wrap="nowrap">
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
                  className="sdg-danger-hover"
                  size="sm"
                  variant="subtle"
                  color="gray"
                  mt={idx === 0 ? 18 : 0}
                  aria-label={`Remove percentile row ${idx + 1}`}
                  disabled={quantiles.length <= 2}
                  onClick={() => {
                    quantileRowIds.removeAt(idx);
                    onPatch({ quantiles: quantiles.filter((_, i) => i !== idx) });
                  }}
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
                  quantiles: [...quantiles, { p: 0.5, value: round((minVal + maxVal) / 2) }],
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

      <Group gap="xs" wrap="wrap">
        <Group gap={4} wrap="nowrap">
          <Button
            size="compact-xs"
            variant="subtle"
            color="indigo"
            leftSection={<Sparkles size={12} />}
            onClick={() => setShowFit((o) => !o)}
          >
            Fit from Pasted Numbers
          </Button>
          <RuleExamplePopover ruleId="fit-samples" />
        </Group>
        <Group gap={4} wrap="nowrap">
          <Button
            size="compact-xs"
            variant="subtle"
            color={whatIf.enabled ? 'orange' : 'gray'}
            leftSection={showWhatIf ? <ChevronDown size={12} /> : <ChevronRight size={12} />}
            rightSection={
              whatIf.enabled ? (
                <Badge size="xs" color="orange" variant="filled">
                  ON
                </Badge>
              ) : null
            }
            onClick={() => setShowWhatIf((o) => !o)}
          >
            What-If / Stress Test Overlay
          </Button>
          <RuleExamplePopover ruleId="what-if" />
        </Group>
      </Group>

      <Collapse in={showFit}>
        <Paper withBorder p="xs" radius="sm">
          <Stack gap={6}>
            <Textarea
              size="xs"
              minRows={2}
              maxRows={4}
              autosize
              label="Paste sample numbers (raw values are never saved)"
              placeholder="e.g. 42, 48, 51, 55, 63, 72, 110, 145, 290"
              value={sampleText}
              onChange={(e) => setSampleText(e.currentTarget.value)}
            />
            <Group justify="space-between">
              <Checkbox
                size="xs"
                label="Integer counts (prefer Poisson / Negative Binomial)"
                checked={discreteHint}
                onChange={(e) => setDiscreteHint(e.currentTarget.checked)}
              />
              <Button
                size="compact-xs"
                loading={fitting}
                leftSection={<Sparkles size={11} />}
                onClick={handleFitSamples}
              >
                Auto-Fit Curve
              </Button>
            </Group>
            {fitNote && (
              <Text size="11px" c={fitNote.ok ? 'teal' : 'red'} aria-live="polite">
                {fitNote.text}
              </Text>
            )}
          </Stack>
        </Paper>
      </Collapse>

      <Collapse in={showWhatIf}>
        <Paper withBorder p="xs" radius="sm">
          <Stack gap="xs">
            <Switch
              size="xs"
              color="orange"
              label="Apply non-destructive What-If shock (keeps base curve intact)"
              checked={Boolean(whatIf.enabled)}
              onChange={(e) => patchWhatIf({ enabled: e.currentTarget.checked })}
            />
            {whatIf.enabled && (
              <Stack gap="xs">
                <SimpleGrid cols={2}>
                  <NumberInput
                    size="xs"
                    label="Shift Median (%)"
                    placeholder="e.g. +20 or -15"
                    min={-95}
                    max={500}
                    step={5}
                    suffix="%"
                    value={Math.round((whatIf.shiftPct ?? 0) * 100)}
                    onChange={(v) => patchWhatIf({ shiftPct: v === '' ? 0 : Number(v) / 100 })}
                  />
                  <NumberInput
                    size="xs"
                    label="Spread / Volatility (×)"
                    min={0.1}
                    max={10}
                    step={0.1}
                    value={whatIf.spreadMultiplier ?? 1}
                    onChange={(v) => patchWhatIf({ spreadMultiplier: v === '' ? 1 : Number(v) })}
                  />
                </SimpleGrid>
                <SimpleGrid cols={3}>
                  <NumberInput
                    size="xs"
                    label="Outlier Chance (%)"
                    min={0}
                    max={50}
                    step={1}
                    suffix="%"
                    value={Math.round((whatIf.outlierRate ?? 0) * 100)}
                    onChange={(v) => patchWhatIf({ outlierRate: v === '' ? 0 : Number(v) / 100 })}
                  />
                  <NumberInput
                    size="xs"
                    label="Outlier Min (×)"
                    min={0.5}
                    max={100}
                    step={0.5}
                    value={whatIf.outlierMinMultiplier ?? 4}
                    onChange={(v) => patchWhatIf({ outlierMinMultiplier: v === '' ? 4 : Number(v) })}
                  />
                  <NumberInput
                    size="xs"
                    label="Outlier Max (×)"
                    min={0.5}
                    max={100}
                    step={0.5}
                    value={whatIf.outlierMaxMultiplier ?? 10}
                    onChange={(v) => patchWhatIf({ outlierMaxMultiplier: v === '' ? 10 : Number(v) })}
                  />
                </SimpleGrid>
              </Stack>
            )}
          </Stack>
        </Paper>
      </Collapse>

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
  const windowRowIds = useStableRowIds(windows.length, 'window');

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
          label={
            <Group gap={6} display="inline-flex">
              <span>Date Distribution</span>
              <RuleExamplePopover ruleId="date-seasonality" />
            </Group>
          }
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
                <Group key={windowRowIds.ids[idx]} gap={4} wrap="nowrap">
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
                    className="sdg-danger-hover"
                    size="sm"
                    variant="subtle"
                    color="gray"
                    aria-label={`Remove anomaly window ${idx + 1}`}
                    onClick={() => {
                      windowRowIds.removeAt(idx);
                      patchSeasonal({ anomalyWindows: windows.filter((_, i) => i !== idx) });
                    }}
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
