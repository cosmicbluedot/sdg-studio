import {
  Accordion,
  Alert,
  Badge,
  Button,
  Checkbox,
  Divider,
  Group,
  Paper,
  ScrollArea,
  SimpleGrid,
  Stack,
  Switch,
  Text,
} from '@mantine/core';
import { AlertTriangle, ArrowLeft, ShieldCheck } from 'lucide-react';
import { useMemo } from 'react';
import type { ProfileApplyOptions, ProfileResponse } from '../../../types';
import { withStableKeys } from '../../../utils/listKeys';

interface ProfilerResultsPreviewProps {
  result: ProfileResponse;
  options: ProfileApplyOptions;
  optionsDirty: boolean;
  onUpdateOption: <K extends keyof ProfileApplyOptions>(key: K, value: ProfileApplyOptions[K]) => void;
  onResetResult: () => void;
}

const APPLY_OPTION_FIELDS: { key: keyof ProfileApplyOptions; label: string }[] = [
  { key: 'applyCurves', label: 'Numeric curves' },
  { key: 'applyCategories', label: 'Weighted categories' },
  { key: 'applyNullRates', label: 'Null rates' },
  { key: 'applySeasonality', label: 'Date seasonality' },
  { key: 'applyCorrelations', label: 'Linked correlations' },
  { key: 'applyNullGroups', label: 'Blank-together groups' },
  { key: 'applyCardinalities', label: 'Parent-child count curves' },
  { key: 'applyCategoricalDeps', label: 'Category CPT rules' },
  { key: 'applyTimeSeries', label: 'Time-series drift' },
  { key: 'applyAutoPii', label: 'Auto-PII Faker rules' },
  { key: 'applyMaskingPolicy', label: 'Copy & Mask policy' },
];

export function ProfilerResultsPreview({
  result,
  options,
  optionsDirty,
  onUpdateOption,
  onResetResult,
}: ProfilerResultsPreviewProps) {
  const profileStats = useMemo(() => {
    const p = result.profile;
    let curves = 0;
    let categories = 0;
    let relationships = 0;
    let joinSketches = 0;
    let piiSuppressed = 0;
    for (const t of p.tables) {
      for (const c of t.columns) {
        if (c.recommendedDistribution && c.quantiles && c.quantiles.length > 0) curves++;
        if (c.categoryCounts && Object.keys(c.categoryCounts).length > 0) categories++;
        if (c.histogramSuppressed && c.detectedPiiStrategy) piiSuppressed++;
      }
      const tableSketches = t.joinSketches?.length ?? 0;
      joinSketches += tableSketches;
      relationships +=
        t.correlations.length +
        t.nullGroups.length +
        t.cardinalities.length +
        t.categoricalDeps.length +
        t.timeSeries.length +
        tableSketches;
    }
    joinSketches += p.joinSketches?.length ?? 0;
    return {
      tables: p.tables.length,
      curves,
      categories,
      relationships,
      joinSketches,
      piiFindings: p.piiFindings.length,
      piiSuppressed,
    };
  }, [result]);

  const errorCount = result.applyResult.remainingIssues.filter((i) => i.severity === 'ERROR').length;
  const warnCount = result.applyResult.remainingIssues.filter((i) => i.severity === 'WARNING').length;

  return (
    <Stack gap="sm">
      <Group justify="space-between" wrap="wrap" gap="xs">
        <Group gap={6} wrap="wrap">
          <Badge size="sm" color="teal" variant="light" leftSection={<ShieldCheck size={12} />}>
            {result.profile.sourceKind === 'BROWSER_WASM'
              ? '100% In-Browser · 0 Bytes Uploaded'
              : 'Zero raw rows stored'}
          </Badge>
          <Badge size="sm" color="indigo" variant="light">
            Source: {result.profile.sourceKind}
          </Badge>
          {result.profile.privacyEnvelope?.trustTier && (
            <Badge size="sm" color="gray" variant="outline">
              {result.profile.privacyEnvelope.trustTier}
            </Badge>
          )}
          <Badge size="sm" color="gray" variant="light">
            k ≥ {result.profile.privacy.kAnonymityThreshold}
          </Badge>
          {result.profile.privacy.differentialPrivacyEnabled && (
            <Badge size="sm" color="teal" variant="outline">
              DP ε = {(result.profile.privacy.epsilon ?? 2.0).toFixed(1)}
            </Badge>
          )}
          {result.profile.privacyEnvelope?.zcdpReceipt && (
            <Badge size="sm" color="teal" variant="light">
              zCDP ε_eff = {result.profile.privacyEnvelope.zcdpReceipt.effectiveEpsilon.toFixed(2)} (
              {result.profile.privacyEnvelope.zcdpReceipt.queryCount} queries)
            </Badge>
          )}
          {profileStats.piiSuppressed > 0 && (
            <Badge size="sm" color="orange" variant="light">
              {profileStats.piiSuppressed} PII histogram(s) suppressed
            </Badge>
          )}
        </Group>
        <Button size="compact-xs" variant="subtle" leftSection={<ArrowLeft size={12} />} onClick={onResetResult}>
          Profile another source
        </Button>
      </Group>

      <SimpleGrid cols={{ base: 2, sm: 4 }} spacing="xs">
        <Paper withBorder p="xs" radius="md">
          <Text size="10px" c="dimmed" tt="uppercase" fw={700}>
            Tables Profiled
          </Text>
          <Text size="lg" fw={700}>
            {profileStats.tables}
          </Text>
        </Paper>
        <Paper withBorder p="xs" radius="md">
          <Text size="10px" c="dimmed" tt="uppercase" fw={700}>
            Curves &amp; Categories
          </Text>
          <Text size="lg" fw={700}>
            {profileStats.curves} / {profileStats.categories}
          </Text>
        </Paper>
        <Paper withBorder p="xs" radius="md">
          <Text size="10px" c="dimmed" tt="uppercase" fw={700}>
            Relationships Found
          </Text>
          <Text size="lg" fw={700}>
            {profileStats.relationships}
          </Text>
        </Paper>
        <Paper withBorder p="xs" radius="md">
          <Text size="10px" c="dimmed" tt="uppercase" fw={700}>
            PII Columns Detected
          </Text>
          <Text size="lg" fw={700} c={profileStats.piiFindings > 0 ? 'orange' : undefined}>
            {profileStats.piiFindings}
          </Text>
        </Paper>
      </SimpleGrid>

      <Paper withBorder p="sm" radius="md">
        <Group justify="space-between" mb="xs">
          <Text size="xs" fw={700}>
            Select what to apply to your project draft
          </Text>
          <Switch
            size="xs"
            color="orange"
            label="Overwrite existing custom rules"
            checked={options.overwriteExisting}
            onChange={(e) => onUpdateOption('overwriteExisting', e.currentTarget.checked)}
          />
        </Group>
        <SimpleGrid cols={{ base: 2, sm: 3 }} spacing={6}>
          {APPLY_OPTION_FIELDS.map(({ key, label }) => (
            <Checkbox
              key={key}
              size="xs"
              label={label}
              checked={options[key]}
              onChange={(e) => onUpdateOption(key, e.currentTarget.checked)}
            />
          ))}
        </SimpleGrid>
        {!optionsDirty && Object.keys(result.applyResult.countsByKind).length > 0 && (
          <Group gap={6} mt="xs" wrap="wrap">
            <Text size="11px" c="dimmed">
              Ready to add:
            </Text>
            {Object.entries(result.applyResult.countsByKind).map(([k, v]) => (
              <Badge key={k} size="xs" variant="dot" color="indigo">
                {v} {k}
              </Badge>
            ))}
          </Group>
        )}
        {optionsDirty && (
          <Text size="11px" c="dimmed" mt="xs">
            Options updated — counts will recompute cleanly when you click Apply to Project Draft.
          </Text>
        )}
      </Paper>

      {(errorCount > 0 || warnCount > 0) && (
        <Alert
          color={errorCount > 0 ? 'red' : 'orange'}
          icon={<AlertTriangle size={15} />}
          title={`Validation preview: ${errorCount} error(s), ${warnCount} warning(s)`}
        >
          <Text size="xs">
            {result.applyResult.remainingIssues
              .slice(0, 3)
              .map((i) => i.message)
              .join(' · ')}
            {result.applyResult.remainingIssues.length > 3
              ? ` (+${result.applyResult.remainingIssues.length - 3} more)`
              : ''}
          </Text>
        </Alert>
      )}

      <ScrollArea.Autosize mah={230} offsetScrollbars>
        <Accordion variant="separated" chevronPosition="left">
          {result.profile.tables.map((t) => (
            <Accordion.Item key={t.table} value={t.table}>
              <Accordion.Control py={6}>
                <Group justify="space-between" pr="xs">
                  <Text size="xs" fw={600} ff="monospace">
                    {t.table}
                  </Text>
                  <Group gap={4}>
                    <Badge size="xs" variant="light" color="gray">
                      {t.rowCount.toLocaleString()} rows ({t.profiledRows.toLocaleString()} sampled)
                    </Badge>
                    {t.correlations.length > 0 && (
                      <Badge size="xs" variant="light" color="indigo">
                        {t.correlations.length} corr
                      </Badge>
                    )}
                    {t.nullGroups.length > 0 && (
                      <Badge size="xs" variant="light" color="gray">
                        {t.nullGroups.length} null grp
                      </Badge>
                    )}
                    {t.categoricalDeps.length > 0 && (
                      <Badge size="xs" variant="light" color="gray">
                        {t.categoricalDeps.length} CPT
                      </Badge>
                    )}
                    {t.cardinalities.length > 0 && (
                      <Badge size="xs" variant="light" color="teal">
                        {t.cardinalities[0].recommendedDistribution}
                      </Badge>
                    )}
                    {(t.joinSketches?.length ?? 0) > 0 && (
                      <Badge size="xs" variant="light" color="indigo">
                        {t.joinSketches!.length} join sketch{t.joinSketches!.length === 1 ? '' : 'es'}
                      </Badge>
                    )}
                  </Group>
                </Group>
              </Accordion.Control>
              <Accordion.Panel>
                <Stack gap={4}>
                  {(t.joinSketches ?? []).map((js) => (
                    <Text key={`${js.parentTable}:${js.fkColumns.join(',')}`} size="11px" c="dimmed" ff="monospace">
                      Join {js.fkColumns.join(',')} → {js.parentTable}: match{' '}
                      {(js.matchedChildRowRatio * 100).toFixed(1)}
                      %, fanout p50/p95/max = {js.fanoutP50.toFixed(1)}/{js.fanoutP95.toFixed(1)}/
                      {js.fanoutMax.toFixed(1)}
                    </Text>
                  ))}
                  {t.columns.map((c) => (
                    <Group key={c.column} justify="space-between" gap="xs" wrap="nowrap">
                      <Group gap={6} wrap="nowrap" style={{ minWidth: 0 }}>
                        <Text size="11px" ff="monospace" truncate>
                          {c.column}
                        </Text>
                        <Text size="10px" c="dimmed">
                          {c.logicalType}
                        </Text>
                        {c.detectedPiiStrategy && (
                          <Badge size="xs" color="orange" variant="light">
                            PII · {c.detectedPiiStrategy}
                          </Badge>
                        )}
                      </Group>
                      <Group gap={4} wrap="nowrap">
                        {c.recommendedDistribution && (
                          <Badge size="xs" variant="outline" color="indigo">
                            {c.recommendedDistribution}
                            {c.fitScorePct != null ? ` (${Math.round(c.fitScorePct)}%)` : ''}
                          </Badge>
                        )}
                        {c.categoryCounts && (
                          <Badge size="xs" variant="outline" color="teal">
                            {Object.keys(c.categoryCounts).length} cats
                          </Badge>
                        )}
                        {c.histogramSuppressed && !c.detectedPiiStrategy && (
                          <Text size="10px" c="dimmed">
                            high-card (omitted)
                          </Text>
                        )}
                        {c.nullRate > 0.005 && (
                          <Text size="10px" c="dimmed">
                            {Math.round(c.nullRate * 100)}% null
                          </Text>
                        )}
                      </Group>
                    </Group>
                  ))}
                </Stack>
              </Accordion.Panel>
            </Accordion.Item>
          ))}
        </Accordion>
      </ScrollArea.Autosize>

      {result.profile.notes.length > 0 && (
        <>
          <Divider />
          <Stack gap={2}>
            {withStableKeys(result.profile.notes, (n) => n).map(({ item: n, key }) => (
              <Text key={key} size="11px" c="dimmed">
                • {n}
              </Text>
            ))}
          </Stack>
        </>
      )}
    </Stack>
  );
}
