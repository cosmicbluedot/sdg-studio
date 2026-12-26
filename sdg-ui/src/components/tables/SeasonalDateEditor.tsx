import {
  ActionIcon,
  Button,
  Collapse,
  Group,
  NumberInput,
  Paper,
  Select,
  SimpleGrid,
  Stack,
  Switch,
  Text,
  TextInput,
} from '@mantine/core';
import { ChevronDown, ChevronRight, Plus, Trash2 } from 'lucide-react';
import { useState } from 'react';
import type {
  AnomalyWindowConfig,
  ColumnDef,
  ColumnRuleConfig,
  SeasonalPatternConfig,
  SeasonalPreset,
} from '../../types';
import { useStableRowIds } from '../../utils/listKeys';
import { CurvePreviewChart } from '../CurvePreviewChart';
import { RuleExamplePopover } from '../RuleExamplePopover';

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

export interface SeasonalDateEditorProps {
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
