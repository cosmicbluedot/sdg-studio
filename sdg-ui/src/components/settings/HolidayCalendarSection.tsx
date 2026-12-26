import { Badge, Checkbox, Group, SimpleGrid, Stack, TagsInput, Text, Title } from '@mantine/core';
import { CalendarDays } from 'lucide-react';
import { useState } from 'react';
import type { HolidayCalendarConfig, HolidayPreset } from '../../types';

const HOLIDAY_PRESETS: { value: HolidayPreset; label: string }[] = [
  { value: 'NYSE', label: 'NYSE (US Equities)' },
  { value: 'TARGET2', label: 'TARGET2 (Eurozone)' },
  { value: 'US_FEDERAL', label: 'US Federal' },
  { value: 'UK_BANK', label: 'UK Bank Holidays' },
];

const ISO_DATE_RE = /^\d{4}-\d{2}-\d{2}$/;

export function isValidIsoCalendarDate(value: string): boolean {
  if (!ISO_DATE_RE.test(value)) return false;
  const [y, m, d] = value.split('-').map(Number);
  const dt = new Date(Date.UTC(y, m - 1, d));
  return dt.getUTCFullYear() === y && dt.getUTCMonth() === m - 1 && dt.getUTCDate() === d;
}

function normalizeDateList(tokens: string[]): { valid: string[]; invalid: string[] } {
  const seen = new Set<string>();
  const valid: string[] = [];
  const invalid: string[] = [];
  for (const item of tokens) {
    for (const raw of item.split(/[\s,]+/)) {
      const trimmed = raw.trim();
      if (!trimmed || seen.has(trimmed)) continue;
      seen.add(trimmed);
      if (isValidIsoCalendarDate(trimmed)) {
        valid.push(trimmed);
      } else {
        invalid.push(trimmed);
      }
    }
  }
  return { valid, invalid };
}

function commitPendingDates(existing: string[], pendingRaw: string): { nextDates: string[]; invalid: string[] } {
  const extra = pendingRaw
    .split(/[\s,]+/)
    .map((s) => s.trim())
    .filter(Boolean);
  const { valid, invalid } = normalizeDateList([...existing, ...extra]);
  return { nextDates: valid, invalid };
}

export interface HolidayCalendarSectionProps {
  value?: HolidayCalendarConfig;
  disabled?: boolean;
  onChange: (next: HolidayCalendarConfig | undefined) => void;
}

export function HolidayCalendarSection({ value, disabled = false, onChange }: HolidayCalendarSectionProps) {
  const [customDraft, setCustomDraft] = useState('');
  const [excludeDraft, setExcludeDraft] = useState('');
  const [customError, setCustomError] = useState<string | null>(null);
  const [excludeError, setExcludeError] = useState<string | null>(null);

  const presets = (value?.presets ?? []).filter((p): p is HolidayPreset => p !== 'NONE');
  const customDates = value?.customDates ?? [];
  const excludeDates = value?.excludeDates ?? [];

  function emitUpdate(patch: Partial<HolidayCalendarConfig>) {
    const nextPresets = patch.presets ?? presets;
    const nextCustom = patch.customDates ?? customDates;
    const nextExclude = patch.excludeDates ?? excludeDates;
    if (nextPresets.length === 0 && nextCustom.length === 0 && nextExclude.length === 0) {
      onChange(undefined);
      return;
    }
    onChange({
      presets: nextPresets.length > 0 ? nextPresets : undefined,
      customDates: nextCustom.length > 0 ? nextCustom : undefined,
      excludeDates: nextExclude.length > 0 ? nextExclude : undefined,
    });
  }

  function handleDatesChange(kind: 'custom' | 'exclude', rawTokens: string[]) {
    const { valid, invalid } = normalizeDateList(rawTokens);
    const err = invalid.length > 0 ? `Invalid date (expected YYYY-MM-DD): ${invalid.join(', ')}` : null;
    if (kind === 'custom') {
      setCustomError(err);
      emitUpdate({ customDates: valid });
    } else {
      setExcludeError(err);
      emitUpdate({ excludeDates: valid });
    }
  }

  function handleDatesBlur(kind: 'custom' | 'exclude') {
    const draft = kind === 'custom' ? customDraft : excludeDraft;
    if (!draft.trim()) return;
    const current = kind === 'custom' ? customDates : excludeDates;
    const { nextDates, invalid } = commitPendingDates(current, draft);
    const err = invalid.length > 0 ? `Invalid date (expected YYYY-MM-DD): ${invalid.join(', ')}` : null;
    if (kind === 'custom') {
      setCustomError(err);
      if (invalid.length === 0) setCustomDraft('');
      emitUpdate({ customDates: nextDates });
    } else {
      setExcludeError(err);
      if (invalid.length === 0) setExcludeDraft('');
      emitUpdate({ excludeDates: nextDates });
    }
  }

  const activeCount = presets.length + customDates.length + excludeDates.length;

  return (
    <section aria-label="Holiday Calendar">
      <Stack gap="sm">
        <Group gap="xs" align="center">
          <CalendarDays size={16} color="var(--mantine-color-indigo-6)" aria-hidden="true" />
          <Title order={5}>Holiday Calendar</Title>
          {activeCount > 0 && (
            <Badge size="xs" variant="light" color="indigo">
              {presets.length} preset{presets.length === 1 ? '' : 's'}
              {customDates.length > 0 ? ` · +${customDates.length} custom` : ''}
              {excludeDates.length > 0 ? ` · -${excludeDates.length} excluded` : ''}
            </Badge>
          )}
        </Group>
        <Text size="xs" c="dimmed">
          Market and bank holiday calendar applied wherever{' '}
          <Text span ff="monospace">
            businessDaysOnly: true
          </Text>{' '}
          is active across columns, seasonal curves, lifecycles, state machines, and non-overlapping schedules.
        </Text>

        <Checkbox.Group
          label="Calendar Presets"
          size="xs"
          value={presets}
          onChange={(vals) => emitUpdate({ presets: vals as HolidayPreset[] })}
        >
          <Group gap="md" mt={6} wrap="wrap">
            {HOLIDAY_PRESETS.map((opt) => (
              <Checkbox key={opt.value} value={opt.value} label={opt.label} size="xs" disabled={disabled} />
            ))}
          </Group>
        </Checkbox.Group>

        <SimpleGrid cols={{ base: 1, sm: 2 }} spacing="sm">
          <TagsInput
            size="xs"
            label="Custom Holiday Dates (YYYY-MM-DD)"
            description="Comma or Enter separated ISO dates to treat as non-business holidays."
            placeholder="2026-12-24, 2026-12-31"
            splitChars={[',', ' ', '\n']}
            disabled={disabled}
            value={customDates}
            searchValue={customDraft}
            onSearchChange={setCustomDraft}
            onChange={(tags) => handleDatesChange('custom', tags)}
            onBlur={() => handleDatesBlur('custom')}
            error={customError}
            clearable
          />
          <TagsInput
            size="xs"
            label="Excluded Dates (YYYY-MM-DD)"
            description="Dates removed from preset holidays and treated as business days."
            placeholder="2026-06-19"
            splitChars={[',', ' ', '\n']}
            disabled={disabled}
            value={excludeDates}
            searchValue={excludeDraft}
            onSearchChange={setExcludeDraft}
            onChange={(tags) => handleDatesChange('exclude', tags)}
            onBlur={() => handleDatesBlur('exclude')}
            error={excludeError}
            clearable
          />
        </SimpleGrid>
      </Stack>
    </section>
  );
}
