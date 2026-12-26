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
} from '@mantine/core';
import { ChevronDown, ChevronRight, Plus, Sparkles, Trash2 } from 'lucide-react';
import { useState } from 'react';
import { api } from '../api';
import type { ColumnDef, ColumnRuleConfig, QuantilePoint, WhatIfOverlayConfig } from '../types';
import { useStableRowIds } from '../utils/listKeys';
import { CurvePreviewChart } from './CurvePreviewChart';
import { RuleExamplePopover } from './RuleExamplePopover';

export { SeasonalDateEditor } from './tables/SeasonalDateEditor';

interface NumericCurveEditorProps {
  col: ColumnDef;
  rule: ColumnRuleConfig;
  onPatch: (patch: Partial<ColumnRuleConfig>) => void;
}

const CURVE_SHAPES = [
  { value: 'UNIFORM', label: 'Flat (Uniform) — every value equally likely' },
  { value: 'NORMAL', label: 'Bell Curve (Normal) — clustered around typical value' },
  { value: 'LOG_NORMAL', label: 'Skewed Money / Tail (Log-Normal) — near median + high tail' },
  { value: 'BETA', label: 'Bounded / Left-Skewed (Beta) — scores, ratings, uptime %' },
  { value: 'PARETO', label: '80/20 Power Law (Pareto) — many small, a few huge' },
  { value: 'POISSON', label: 'Event Counts (Poisson) — steady discrete counts (0, 1, 2…)' },
  { value: 'NEGATIVE_BINOMIAL', label: 'Spiky Counts (Negative Binomial) — many low + bursty spikes' },
  { value: 'EMPIRICAL', label: 'Real-World Curve (Empirical) — exact percentiles / two peaks' },
];

const round = (v: number) => Math.round(v * 100) / 100;
const optNum = (v: string | number): number | undefined => (v === '' ? undefined : Number(v));

function renderNum(
  label: string,
  value: number | string | undefined,
  onChange: (v: string | number) => void,
  opts?: { placeholder?: string; description?: string; min?: number; max?: number; step?: number; suffix?: string }
) {
  return <NumberInput size="xs" label={label} value={value ?? ''} onChange={onChange} {...opts} />;
}

/**
 * Plain-English numeric curve designer embedded inside the Column Rule Editor Drawer.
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
      const sr = res.suggestedRule;
      onPatch({
        distribution: sr.distribution,
        min: sr.min,
        max: sr.max,
        mean: sr.mean,
        median: sr.median,
        stdDev: sr.stdDev,
        p10: sr.p10,
        p90: sr.p90,
        alpha: sr.alpha,
        beta: sr.beta,
        dispersion: sr.dispersion,
        zeroRate: sr.zeroRate,
        quantiles: sr.quantiles,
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
    const span = Math.max(10, maxVal - minVal);
    // biome-ignore format: compact preset breakpoints
    const ratios: [number, number][] = kind === 'bimodal'
      ? [[0, 0], [0.1, 0.12], [0.3, 0.18], [0.45, 0.25], [0.55, 0.72], [0.75, 0.8], [0.9, 0.88], [1, 1]]
      : [[0, 0], [0.25, 0.08], [0.5, 0.18], [0.75, 0.35], [0.9, 0.62], [0.98, 0.88], [1, 1]];
    onPatch({ distribution: 'EMPIRICAL', quantiles: ratios.map(([p, f]) => ({ p, value: round(minVal + span * f) })) });
  }

  function updateQuantile(idx: number, patch: Partial<QuantilePoint>) {
    onPatch({ quantiles: quantiles.map((q, i) => (i === idx ? { ...q, ...patch } : q)) });
  }

  return (
    <Stack gap="sm">
      <SimpleGrid cols={isInt ? 2 : 3}>
        {renderNum('Min', minVal, (v) => onPatch({ min: v === '' ? 0 : Number(v) }))}
        {renderNum('Max', maxVal, (v) => onPatch({ max: v === '' ? 1000 : Number(v) }))}
        {!isInt &&
          renderNum('Decimals', rule.scale ?? col.scale ?? 2, (v) => onPatch({ scale: v === '' ? 2 : Number(v) }), {
            min: 0,
            max: 6,
          })}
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
        data={CURVE_SHAPES}
        value={dist}
        onChange={(v) => {
          const next = (v as ColumnRuleConfig['distribution']) ?? 'UNIFORM';
          if (next === 'EMPIRICAL' && quantiles.length < 2) applyEmpiricalPreset('skewed');
          else onPatch({ distribution: next });
        }}
      />

      {(dist === 'NORMAL' || dist === 'LOG_NORMAL') && (
        <Stack gap="xs">
          <SimpleGrid cols={3}>
            {renderNum('Typical (Median)', rule.median, (v) => onPatch({ median: optNum(v) }), {
              placeholder: dist === 'NORMAL' ? 'Midpoint' : 'Auto',
            })}
            {renderNum('Low 10% (P10)', rule.p10, (v) => onPatch({ p10: optNum(v) }), { placeholder: 'Optional' })}
            {renderNum('High 90% (P90)', rule.p90, (v) => onPatch({ p90: optNum(v) }), { placeholder: 'Optional' })}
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
              {renderNum('Mean (optional)', rule.mean, (v) => onPatch({ mean: optNum(v) }), {
                placeholder: 'Midpoint',
              })}
              {renderNum('Std Dev (optional)', rule.stdDev, (v) => onPatch({ stdDev: optNum(v) }), {
                placeholder: 'Auto',
              })}
            </SimpleGrid>
          </Collapse>
        </Stack>
      )}

      {(dist === 'POISSON' || dist === 'NEGATIVE_BINOMIAL') && (
        <SimpleGrid cols={dist === 'NEGATIVE_BINOMIAL' ? 2 : 1}>
          {renderNum('Average Count (Mean)', rule.mean, (v) => onPatch({ mean: optNum(v) }), {
            description: 'Typical discrete count per row',
            min: 0.1,
            step: 0.5,
            placeholder: 'Auto',
          })}
          {dist === 'NEGATIVE_BINOMIAL' &&
            renderNum('Spikiness / Dispersion (r)', rule.dispersion, (v) => onPatch({ dispersion: optNum(v) }), {
              description: 'Smaller r = heavier spikes (0.5–10)',
              min: 0.1,
              step: 0.25,
              placeholder: '1.0',
            })}
        </SimpleGrid>
      )}

      {dist === 'BETA' && (
        <Stack gap={6}>
          <SimpleGrid cols={2}>
            {renderNum('Alpha (α)', rule.alpha, (v) => onPatch({ alpha: optNum(v) }), {
              min: 0.1,
              step: 0.25,
              placeholder: '5.0',
            })}
            {renderNum('Beta (β)', rule.beta, (v) => onPatch({ beta: optNum(v) }), {
              min: 0.1,
              step: 0.25,
              placeholder: '2.0',
            })}
          </SimpleGrid>
          <Group gap={4} wrap="wrap">
            <Text size="10px" c="dimmed">
              Presets:
            </Text>
            {(
              [
                ['Left-Skewed (5 / 1.5)', 5, 1.5],
                ['Right-Skewed (1.5 / 5)', 1.5, 5],
                ['U-Shaped (0.5 / 0.5)', 0.5, 0.5],
              ] as const
            ).map(([label, alpha, beta]) => (
              <Button key={label} size="compact-xs" variant="light" onClick={() => onPatch({ alpha, beta })}>
                {label}
              </Button>
            ))}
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
            onChange={(v) => onPatch({ alpha: optNum(v) })}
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
              onClick={() => onPatch({ quantiles: [...quantiles, { p: 0.5, value: round((minVal + maxVal) / 2) }] })}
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
                  {renderNum(
                    'Shift Median (%)',
                    Math.round((whatIf.shiftPct ?? 0) * 100),
                    (v) => patchWhatIf({ shiftPct: v === '' ? 0 : Number(v) / 100 }),
                    { placeholder: 'e.g. +20 or -15', min: -95, max: 500, step: 5, suffix: '%' }
                  )}
                  {renderNum(
                    'Spread / Volatility (×)',
                    whatIf.spreadMultiplier ?? 1,
                    (v) => patchWhatIf({ spreadMultiplier: v === '' ? 1 : Number(v) }),
                    { min: 0.1, max: 10, step: 0.1 }
                  )}
                </SimpleGrid>
                <SimpleGrid cols={3}>
                  {renderNum(
                    'Outlier Chance (%)',
                    Math.round((whatIf.outlierRate ?? 0) * 100),
                    (v) => patchWhatIf({ outlierRate: v === '' ? 0 : Number(v) / 100 }),
                    { min: 0, max: 50, step: 1, suffix: '%' }
                  )}
                  {renderNum(
                    'Outlier Min (×)',
                    whatIf.outlierMinMultiplier ?? 4,
                    (v) => patchWhatIf({ outlierMinMultiplier: v === '' ? 4 : Number(v) }),
                    { min: 0.5, max: 100, step: 0.5 }
                  )}
                  {renderNum(
                    'Outlier Max (×)',
                    whatIf.outlierMaxMultiplier ?? 10,
                    (v) => patchWhatIf({ outlierMaxMultiplier: v === '' ? 10 : Number(v) }),
                    { min: 0.5, max: 100, step: 0.5 }
                  )}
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
