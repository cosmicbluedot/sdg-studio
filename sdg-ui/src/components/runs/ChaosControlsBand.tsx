import { Alert, Badge, Checkbox, MultiSelect, NumberInput, SimpleGrid, Stack, Switch, Text } from '@mantine/core';
import { AlertTriangle, Zap } from 'lucide-react';
import { useMemo, useState } from 'react';
import { type ChaosConfig, type ChaosMode, formatTableId, type TableDef } from '../../types';
import { StudioDisclosureBand } from '../ui/StudioDisclosureBand';

export const DEFAULT_CHAOS_CONFIG: ChaosConfig = {
  enabled: false,
  rate: 0.01,
  modes: [],
  targetTables: [],
  allowConstraintViolations: false,
  maxInjections: null,
};

const CHAOS_MODE_OPTIONS: { value: ChaosMode; label: string }[] = [
  { value: 'NULL_NON_NULLABLE', label: 'Null Non-Nullable' },
  { value: 'NUMERIC_OUTLIER', label: 'Numeric Outlier' },
  { value: 'STRING_TRUNCATE_OVERFLOW', label: 'String Truncate / Overflow' },
  { value: 'BAD_DATE_FORMAT', label: 'Bad Date Format' },
  { value: 'DUPLICATE_ROW', label: 'Duplicate Row' },
  { value: 'FK_ORPHAN', label: 'FK Orphan' },
];

export interface ChaosControlsBandProps {
  chaosConfig: ChaosConfig;
  onChange: (next: ChaosConfig) => void;
  tables: TableDef[];
  includesJdbc: boolean;
}

export function ChaosControlsBand({ chaosConfig, onChange, tables, includesJdbc }: ChaosControlsBandProps) {
  const [opened, setOpened] = useState(false);

  const enabled = Boolean(chaosConfig.enabled);
  const effectiveRate =
    typeof chaosConfig.rate === 'number' && Number.isFinite(chaosConfig.rate) ? chaosConfig.rate : 0.01;
  const ratePct = Math.round(effectiveRate * 10000) / 100;
  const modes = chaosConfig.modes ?? [];
  const targetTables = chaosConfig.targetTables ?? [];
  const allowViolations = Boolean(chaosConfig.allowConstraintViolations);
  const showJdbcWarning = enabled && effectiveRate > 0 && includesJdbc && !allowViolations;

  const tableOptions = useMemo(() => tables.map((t) => formatTableId(t.id)), [tables]);

  return (
    <Stack gap="xs">
      <StudioDisclosureBand
        title="Opt-In Chaos Injection"
        icon={
          <Zap
            size={14}
            aria-hidden="true"
            style={{ color: enabled ? 'var(--mantine-color-orange-6)' : 'var(--mantine-color-dimmed)' }}
          />
        }
        opened={opened}
        onToggle={setOpened}
        badge={
          enabled ? (
            <Badge
              size="xs"
              variant="light"
              color={showJdbcWarning ? 'orange' : 'indigo'}
              style={{ textTransform: 'none' }}
            >
              {ratePct}% · {modes.length > 0 ? `${modes.length} mode${modes.length === 1 ? '' : 's'}` : 'All modes'}
              {showJdbcWarning ? ' · JDBC guard' : ''}
            </Badge>
          ) : undefined
        }
      >
        <Stack gap="sm">
          <GroupSwitchRow
            enabled={enabled}
            allowViolations={allowViolations}
            onToggleEnabled={(checked) =>
              onChange({
                ...chaosConfig,
                enabled: checked,
                rate: typeof chaosConfig.rate === 'number' ? chaosConfig.rate : 0.01,
              })
            }
            onToggleAllowViolations={(checked) => onChange({ ...chaosConfig, allowConstraintViolations: checked })}
          />

          <SimpleGrid cols={{ base: 1, sm: 3 }} spacing="sm">
            <NumberInput
              size="xs"
              label="Injection Rate (%)"
              description="0% to 50% of observed cells/rows"
              min={0}
              max={50}
              step={0.5}
              decimalScale={2}
              suffix="%"
              className="sdg-num"
              disabled={!enabled}
              value={ratePct}
              onChange={(v) => {
                if (typeof v === 'number' && Number.isFinite(v)) {
                  const clamped = Math.min(50, Math.max(0, v));
                  onChange({ ...chaosConfig, rate: clamped / 100 });
                }
              }}
            />
            <NumberInput
              size="xs"
              label="Max Injections (optional)"
              description="Cap total faults injected per run"
              min={0}
              allowDecimal={false}
              placeholder="Unlimited"
              className="sdg-num"
              disabled={!enabled}
              value={chaosConfig.maxInjections ?? ''}
              onChange={(v) => {
                onChange({
                  ...chaosConfig,
                  maxInjections: typeof v === 'number' && Number.isFinite(v) && v >= 0 ? Math.trunc(v) : null,
                });
              }}
            />
            <MultiSelect
              size="xs"
              label="Target Tables (optional)"
              description="Restrict faults to selected tables"
              placeholder="All generated tables"
              searchable
              clearable
              disabled={!enabled}
              data={tableOptions}
              value={targetTables}
              onChange={(vals) => onChange({ ...chaosConfig, targetTables: vals })}
            />
          </SimpleGrid>

          <Checkbox.Group
            size="sm"
            label="Chaos Fault Modes"
            description="Select specific fault modes, or leave empty to rotate across all 6 modes."
            value={modes}
            onChange={(vals) => onChange({ ...chaosConfig, modes: vals as ChaosMode[] })}
          >
            <SimpleGrid cols={{ base: 1, sm: 2, md: 3 }} spacing="sm" verticalSpacing="sm" mt={6}>
              {CHAOS_MODE_OPTIONS.map((opt) => (
                <Checkbox key={opt.value} value={opt.value} label={opt.label} size="sm" disabled={!enabled} />
              ))}
            </SimpleGrid>
          </Checkbox.Group>
        </Stack>
      </StudioDisclosureBand>

      {showJdbcWarning && (
        <Alert
          color="orange"
          variant="light"
          py={8}
          icon={<AlertTriangle size={15} aria-hidden="true" />}
          title="JDBC Chaos Guard Active"
        >
          <Text size="xs">
            Direct DB (JDBC) export blocks chaos-mutated streams unless{' '}
            <Text span fw={600}>
              Allow JDBC constraint violations
            </Text>{' '}
            is enabled, because injected faults intentionally violate PK, FK, NOT NULL, or type constraints.
          </Text>
        </Alert>
      )}
    </Stack>
  );
}

function GroupSwitchRow({
  enabled,
  allowViolations,
  onToggleEnabled,
  onToggleAllowViolations,
}: {
  enabled: boolean;
  allowViolations: boolean;
  onToggleEnabled: (checked: boolean) => void;
  onToggleAllowViolations: (checked: boolean) => void;
}) {
  return (
    <SimpleGrid cols={{ base: 1, sm: 2 }} spacing="sm">
      <Switch
        size="xs"
        label="Enable Chaos Fault Injection"
        description="Inject deterministic outer-loop faults for resilience and parser testing"
        checked={enabled}
        onChange={(e) => onToggleEnabled(e.currentTarget.checked)}
      />
      <Switch
        size="xs"
        label="Allow JDBC constraint violations"
        description="Explicitly permit exporting chaos-mutated streams to Direct DB (JDBC) targets"
        checked={allowViolations}
        disabled={!enabled}
        onChange={(e) => onToggleAllowViolations(e.currentTarget.checked)}
      />
    </SimpleGrid>
  );
}
