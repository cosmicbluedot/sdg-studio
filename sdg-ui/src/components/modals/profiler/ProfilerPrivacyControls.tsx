import { Badge, Group, NumberInput, Paper, SimpleGrid, Slider, Stack, Switch, Text } from '@mantine/core';
import { Lock } from 'lucide-react';
import type { Dispatch, SetStateAction } from 'react';
import type { PrivacySettings } from '../../../types';
import { RuleExamplePopover } from '../../RuleExamplePopover';

interface ProfilerPrivacyControlsProps {
  privacy: PrivacySettings;
  onChange: Dispatch<SetStateAction<PrivacySettings>>;
}

export function ProfilerPrivacyControls({ privacy, onChange }: ProfilerPrivacyControlsProps) {
  return (
    <Paper withBorder p="sm" radius="md">
      <Group gap="xs" mb="xs">
        <Lock size={14} color="var(--mantine-color-teal-6)" />
        <Text size="xs" fw={700}>
          Privacy &amp; Sampling Guardrails
        </Text>
        <RuleExamplePopover ruleId="differential-privacy" />
      </Group>
      <SimpleGrid cols={{ base: 1, sm: 2 }} spacing="sm">
        <Stack gap={6}>
          <Switch
            size="xs"
            label="Enable Differential Privacy (ε)"
            description="Adds Laplace noise to counts/histograms and PAVA-monotonic perturbation to quantiles."
            checked={privacy.differentialPrivacyEnabled}
            onChange={(e) =>
              onChange((p) => ({
                ...p,
                differentialPrivacyEnabled: e.currentTarget.checked,
                epsilon: e.currentTarget.checked ? (p.epsilon ?? 2.0) : p.epsilon,
              }))
            }
          />
          {privacy.differentialPrivacyEnabled && (
            <div>
              <Group justify="space-between" mb={2}>
                <Text size="11px" c="dimmed">
                  Privacy budget (ε) — lower is stricter
                </Text>
                <Badge size="xs" variant="light" color="teal">
                  ε = {(privacy.epsilon ?? 2.0).toFixed(1)}
                </Badge>
              </Group>
              <Slider
                size="xs"
                min={0.5}
                max={10}
                step={0.5}
                aria-label="Differential privacy epsilon"
                thumbLabel="Privacy budget epsilon"
                thumbProps={{ 'aria-label': 'Privacy budget epsilon' }}
                value={privacy.epsilon ?? 2.0}
                onChange={(v) => onChange((p) => ({ ...p, epsilon: v }))}
                marks={[
                  { value: 0.5, label: '0.5' },
                  { value: 2, label: '2.0' },
                  { value: 5, label: '5.0' },
                  { value: 10, label: '10' },
                ]}
              />
            </div>
          )}
        </Stack>
        <SimpleGrid cols={2} spacing="xs">
          <NumberInput
            size="xs"
            label="k-anonymity min"
            description="Hide values below k"
            min={1}
            max={1000}
            value={privacy.kAnonymityThreshold}
            onChange={(v) => onChange((p) => ({ ...p, kAnonymityThreshold: Math.max(1, Number(v) || 5) }))}
          />
          <NumberInput
            size="xs"
            label="Max rows / table"
            description="Bounded reservoir"
            min={100}
            max={25000}
            step={500}
            value={privacy.maxSampleRowsPerTable}
            onChange={(v) =>
              onChange((p) => ({
                ...p,
                maxSampleRowsPerTable: Math.min(25000, Math.max(100, Number(v) || 5000)),
              }))
            }
          />
          <Switch
            size="xs"
            label="Suppress PII histograms"
            checked={privacy.suppressPiiHistograms}
            onChange={(e) => onChange((p) => ({ ...p, suppressPiiHistograms: e.currentTarget.checked }))}
            style={{ gridColumn: '1 / -1' }}
          />
        </SimpleGrid>
      </SimpleGrid>
    </Paper>
  );
}
